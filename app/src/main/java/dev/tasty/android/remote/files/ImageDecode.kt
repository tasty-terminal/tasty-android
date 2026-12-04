package dev.tasty.android.remote.files

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.annotation.WorkerThread
import androidx.core.graphics.createBitmap
import dev.tasty.android.core.AppImageFormat
import dev.tasty.android.core.ImageDecodeException
import dev.tasty.android.core.ImageLimits
import dev.tasty.android.core.imageDecode
import java.io.IOException
import java.nio.ByteBuffer

/** What decoding an image gave. */
sealed interface ImageResult {
    /**
     * The pixels: [bitmap], scaled down to the decode's [DecodeTarget] when the image is larger,
     * of an image of [width] × [height] as it names them.
     */
    class Decoded(
        val bitmap: Bitmap,
        val width: Int,
        val height: Int,
    ) : ImageResult

    /** No pixels: a decode size limit or a decoder failure. */
    data class Failed(
        val failure: ViewerFailure,
    ) : ImageResult
}

/**
 * Android's `ImageDecoder`. Its header listener gets the size the decoder read from the image
 * before the decoder allocates the bitmap; a size past the limit ends the decode there, by throwing
 * from the listener. A size within the limit but past the target is decoded at the target's size.
 *
 * By default the decoder picks the pixel format closest to the source, RGBA_F16 (8 bytes a pixel)
 * for a 16-bit PNG; the listener asks for the low-RAM policy instead, under which the default
 * allocator keeps 8 bits a channel, 4 bytes a pixel (it gives RGB_565 only to a mutable or
 * software bitmap, and this one is neither; it may be a hardware bitmap). The bitmap is then
 * judged on its own bytes.
 */
internal object PlatformImageDecoder {
    /** Thrown from the header listener to end a decode before its pixels. */
    private class HeaderRefused : RuntimeException() {
        override fun fillInStackTrace(): Throwable = this
    }

    @WorkerThread
    fun decode(
        bytes: ByteArray,
        format: FileFormat,
        limit: DecodeLimit,
        target: DecodeTarget = DecodeTarget.DRAWABLE,
    ): ImageResult {
        val drawable = target.drawable()
        var refused: ViewerFailure? = null
        var named = 0 to 0
        val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        val bitmap =
            try {
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    val width = info.size.width
                    val height = info.size.height
                    named = width to height
                    refused =
                        when (val verdict = limit.check(width.toLong(), height.toLong())) {
                            DecodeVerdict.Fits -> null
                            DecodeVerdict.NoSize -> ViewerFailure.DecodeFailed(format)
                            is DecodeVerdict.TooLarge -> viewerFailure(verdict, width.toLong(), height.toLong(), limit)
                        }
                    if (refused != null) throw HeaderRefused()
                    decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
                    val (outWidth, outHeight) = drawable.sizeFor(width, height)
                    if (outWidth != width || outHeight != height) decoder.setTargetSize(outWidth, outHeight)
                }
            } catch (_: HeaderRefused) {
                return ImageResult.Failed(checkNotNull(refused))
            } catch (_: IOException) {
                // DecodeException is an IOException: a file the decoder cannot read, or no
                // decoder for its content.
                return ImageResult.Failed(ViewerFailure.DecodeFailed(format))
            }
        if (!drawable.holds(bitmap.byteCount.toLong())) {
            bitmap.recycle()
            val (width, height) = named
            val failure = ViewerFailure.DecodeTooLarge(width.toLong(), height.toLong(), DecodeExcess.Memory, limit)
            return ImageResult.Failed(failure)
        }
        return ImageResult.Decoded(bitmap, named.first, named.second)
    }
}

/**
 * The app's own decoder (Rust), for the formats of the table that Android's decoder does not open.
 * It checks the size it reads from the image, and the memory the decode would take, before any
 * pixel; then the pixels are copied into a bitmap a few rows at a time.
 */
internal object AppImageDecoder {
    /**
     * The most bytes alive at once in the Rust decode: the file, the TIFF reader's buffer, its
     * output, the RGBA copy and the scaled one, on the decode's own path.
     */
    const val MAX_BYTES = 512L * 1024 * 1024

    /** About how many bytes of rows are copied to the bitmap at once. */
    private const val COPY_BYTES = 1 shl 20

    @WorkerThread
    fun decode(
        bytes: ByteArray,
        format: FileFormat,
        limit: DecodeLimit,
        target: DecodeTarget = DecodeTarget.DRAWABLE,
    ): ImageResult {
        val appFormat =
            when (format) {
                FileFormat.Tiff -> AppImageFormat.TIFF

                FileFormat.Png, FileFormat.Jpeg, FileFormat.Gif, FileFormat.Webp, FileFormat.Bmp,
                FileFormat.Ico, FileFormat.Markdown, FileFormat.Html, FileFormat.Svg,
                -> return ImageResult.Failed(ViewerFailure.DecodeFailed(format))
            }
        val drawable = target.drawable()
        val limits =
            ImageLimits(limit.side.toUInt(), limit.pixels.toULong(), MAX_BYTES.toULong(), drawable.pixels.toULong())
        val image =
            try {
                imageDecode(bytes, appFormat, limits)
            } catch (e: ImageDecodeException) {
                return ImageResult.Failed(viewerFailure(e, format, limit))
            }
        return image.use {
            val width = it.width().toInt()
            val height = it.height().toInt()
            val sourceWidth = it.sourceWidth().toLong()
            val sourceHeight = it.sourceHeight().toLong()
            if (!drawable.holds(width.toLong() * height * DecodeTarget.BYTES_PER_PIXEL)) {
                val failure = ViewerFailure.DecodeTooLarge(sourceWidth, sourceHeight, DecodeExcess.Memory, limit)
                return ImageResult.Failed(failure)
            }
            val bitmap =
                try {
                    createBitmap(width, height, Bitmap.Config.ARGB_8888)
                } catch (_: OutOfMemoryError) {
                    val failure = ViewerFailure.DecodeTooLarge(sourceWidth, sourceHeight, DecodeExcess.Memory, limit)
                    return ImageResult.Failed(failure)
                }
            val step = maxOf(1, COPY_BYTES / (width * 4))
            var first = 0
            while (first < height) {
                val count = minOf(step, height - first)
                val rows = ByteBuffer.wrap(it.argbRows(first.toUInt(), count.toUInt())).asIntBuffer()
                val colors = IntArray(rows.remaining())
                rows.get(colors)
                bitmap.setPixels(colors, 0, width, 0, first, width, count)
                first += count
            }
            ImageResult.Decoded(bitmap, sourceWidth.toInt(), sourceHeight.toInt())
        }
    }
}

/**
 * Sends an image to the decoder its viewer names. The image is refused when the size it names is
 * past [limit]; within it, the bitmap is at most [target]'s bytes (by default what every Android
 * version draws), scaled down when the image is larger. A screen that shows a smaller view may pass
 * a smaller target; a larger one is held to [DecodeTarget.DRAWABLE].
 */
object ImageDecode {
    @WorkerThread
    fun decode(
        bytes: ByteArray,
        viewer: Viewer.Image,
        limit: DecodeLimit = DecodeLimit.IMAGE,
        target: DecodeTarget = DecodeTarget.DRAWABLE,
    ): ImageResult =
        when (viewer.decoder) {
            ImageDecoderKind.Platform -> PlatformImageDecoder.decode(bytes, viewer.format, limit, target.drawable())
            ImageDecoderKind.App -> AppImageDecoder.decode(bytes, viewer.format, limit, target.drawable())
        }
}
