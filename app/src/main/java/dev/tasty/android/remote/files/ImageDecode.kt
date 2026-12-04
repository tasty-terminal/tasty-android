package dev.tasty.android.remote.files

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.annotation.WorkerThread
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
