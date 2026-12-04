package dev.tasty.android.remote.files

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.RenderNode
import android.os.Build
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer

/**
 * What Android's `ImageDecoder` does with each image format of the viewer's table on this device:
 * whether it opens the format, and whether its header listener gets the image's size before any
 * pixel is made, so a size past the limit ends the decode there. The log lines (tag [TAG]) record
 * the measurements: the size the listener saw and how much the native heap grew.
 */
@RunWith(AndroidJUnit4::class)
class PlatformDecodeTest {
    private fun say(
        label: String,
        vararg fields: Pair<String, Any?>,
    ) {
        val parts = listOf("api=${Build.VERSION.SDK_INT}", label) + fields.map { "${it.first}=${it.second}" }
        Log.i(TAG, parts.joinToString(" "))
    }

    /** Whether the platform decodes a small whole image of [format] to its size. */
    private fun opens(format: FileFormat): Boolean {
        val bytes = ImageSamples.small(format, SMALL_WIDTH, SMALL_HEIGHT)
        val outcome =
            try {
                val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes)))
                val size = "${bitmap.width}x${bitmap.height}"
                bitmap.recycle()
                size
            } catch (e: Exception) {
                e.javaClass.simpleName
            }
        say("open", "format" to format, "bytes" to bytes.size, "outcome" to outcome)
        return outcome == "${SMALL_WIDTH}x$SMALL_HEIGHT"
    }

    private class Stop : RuntimeException()

    /**
     * Decodes a header of [format] naming [width] × [height] with a listener that throws, and
     * gives the size the listener saw (null if it did not run) and the native heap's growth.
     */
    private fun headerStop(
        format: FileFormat,
        width: Int,
        height: Int,
    ): Pair<String?, Long> {
        val bytes = ImageSamples.header(format, width, height)
        var seen: String? = null
        System.gc()
        val before = Debug.getNativeHeapAllocatedSize()
        var peak = before
        val outcome =
            try {
                val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                val bitmap =
                    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        seen = "${info.size.width}x${info.size.height}"
                        peak = maxOf(peak, Debug.getNativeHeapAllocatedSize())
                        throw Stop()
                    }
                bitmap.recycle()
                "decoded"
            } catch (_: Stop) {
                "stopped"
            } catch (e: Exception) {
                e.javaClass.simpleName
            }
        peak = maxOf(peak, Debug.getNativeHeapAllocatedSize())
        val grew = peak - before
        say(
            "header",
            "format" to format,
            "named" to "${width}x$height",
            "bytes" to bytes.size,
            "seen" to seen,
            "outcome" to outcome,
            "nativeGrewKiB" to grew / 1024,
        )
        return seen to grew
    }

    @Test
    fun theDispatchSendsToThePlatformExactlyTheFormatsItOpens() {
        val opened = ImageSamples.formats.filter { opens(it) }.toSet()
        val dispatched = ImageSamples.formats.filter { onThePlatform(it) }.toSet()
        assertEquals(dispatched, opened)
    }

    @Test
    fun theHeaderListenerSeesTheSizeBeforeAnyPixel() {
        for (format in ImageSamples.formats) {
            val (seen, grew) = headerStop(format, OVER_PIXELS, OVER_PIXELS)
            if (!onThePlatform(format)) continue
            val expected = if (format == FileFormat.Ico) null else "${OVER_PIXELS}x$OVER_PIXELS"
            if (expected != null) assertEquals("$format", expected, seen)
            // A bitmap of the named size would be 160 MiB; nothing near it was allocated.
            assertTrue("$format grew $grew", grew < 16L * 1024 * 1024)
        }
    }

    @Test
    fun aWholeDecodeOfALargeImageAllocatesItsPixels() {
        System.gc()
        val before = Debug.getNativeHeapAllocatedSize()
        val source = ImageDecoder.createSource(ByteBuffer.wrap(ImageSamples.png(4000, 4000)))
        val bitmap =
            ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        val grew = Debug.getNativeHeapAllocatedSize() - before
        say(
            "whole",
            "size" to "${bitmap.width}x${bitmap.height}",
            "config" to bitmap.config,
            "bytes" to bitmap.allocationByteCount,
            "nativeGrewKiB" to grew / 1024,
        )
        assertTrue(grew >= bitmap.allocationByteCount / 2)
        bitmap.recycle()
    }

    @Test
    fun theViewerRefusesAnImagePastTheLimitAtItsHeader() {
        for (format in ImageSamples.formats) {
            if (!onThePlatform(format)) continue
            val cases =
                if (format == FileFormat.Ico) {
                    // An icon names at most 256 on a side in its own directory; its PNG names more.
                    listOf(OVER_PIXELS to OVER_PIXELS to DecodeExcess.Pixels)
                } else {
                    listOf(
                        OVER_PIXELS to OVER_PIXELS to DecodeExcess.Pixels,
                        OVER_SIDE to 8 to DecodeExcess.Side,
                        8 to OVER_SIDE to DecodeExcess.Side,
                    )
                }
            for ((size, excess) in cases) {
                val (width, height) = size
                val bytes = ImageSamples.header(format, width, height)
                val result = PlatformImageDecoder.decode(bytes, format, DecodeLimit.IMAGE)
                say("limit", "format" to format, "named" to "${width}x$height", "result" to describe(result))
                assertEquals(
                    "$format ${width}x$height",
                    ViewerFailure.DecodeTooLarge(width.toLong(), height.toLong(), excess, DecodeLimit.IMAGE),
                    (result as ImageResult.Failed).failure,
                )
            }
            val bytes = ImageSamples.small(format, SMALL_WIDTH, SMALL_HEIGHT)
            val small = PlatformImageDecoder.decode(bytes, format, DecodeLimit.IMAGE)
            assertEquals("$format", "${SMALL_WIDTH}x$SMALL_HEIGHT", describe(small))
        }
    }

    /** Whether a screen's canvas draws [bitmap]: "drawn" or the class of what it threw. */
    private fun draw(bitmap: Bitmap): String {
        val node = RenderNode("draw")
        node.setPosition(0, 0, 10, 10)
        val outcome =
            try {
                val canvas = node.beginRecording()
                try {
                    canvas.drawBitmap(bitmap, 0f, 0f, null)
                } finally {
                    node.endRecording()
                }
                "drawn"
            } catch (e: RuntimeException) {
                e.javaClass.simpleName
            }
        node.discardDisplayList()
        return outcome
    }

    @Test
    fun anImageWithinTheLimitButPastWhatACanvasDrawsIsDecodedSmaller() {
        val bytes = ImageSamples.png(WITHIN_LIMIT, WITHIN_LIMIT)
        System.gc()
        val before = Debug.getNativeHeapAllocatedSize()
        val result = PlatformImageDecoder.decode(bytes, FileFormat.Png, DecodeLimit.IMAGE)
        val grew = Debug.getNativeHeapAllocatedSize() - before
        val decoded = result as ImageResult.Decoded
        val bitmap = decoded.bitmap
        val outcome = draw(bitmap)
        say(
            "target",
            "named" to "${decoded.width}x${decoded.height}",
            "bitmap" to "${bitmap.width}x${bitmap.height}",
            "bytes" to bitmap.allocationByteCount,
            "nativeGrewKiB" to grew / 1024,
            "draw" to outcome,
        )
        assertEquals(WITHIN_LIMIT to WITHIN_LIMIT, decoded.width to decoded.height)
        assertEquals(DecodeTarget.DRAWABLE.sizeFor(WITHIN_LIMIT, WITHIN_LIMIT), bitmap.width to bitmap.height)
        assertTrue(bitmap.byteCount <= DecodeTarget.DRAWABLE.bytes)
        assertEquals("drawn", outcome)
        bitmap.recycle()
    }

    /**
     * A 16-bit PNG, alone or in an icon, past the target: under the decoder's default policy its
     * bitmap would be RGBA_F16, 8 bytes a pixel, twice the target at the target's size. It is
     * 4 bytes a pixel within the target (a hardware bitmap from the default allocator, or
     * ARGB_8888), and a canvas draws it.
     */
    @Test
    fun aSixteenBitPngIsDecodedToArgb8888WithinTheTarget() {
        val small = ImageSamples.png16(SMALL_WIDTH, SMALL_HEIGHT, alpha = true)
        val natural = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(small)))
        say(
            "16bit",
            "sample" to "png-rgba16-default-policy",
            "config" to natural.config,
            "bytesPerPixel" to bytesPerPixel(natural),
        )
        natural.recycle()
        // Each sample is made when it is decoded, so only one is held at a time.
        val samples =
            listOf<Triple<String, FileFormat, () -> ByteArray>>(
                Triple("png-rgba16", FileFormat.Png) { ImageSamples.png16(WITHIN_LIMIT, WITHIN_LIMIT, alpha = true) },
                Triple("png-grey16", FileFormat.Png) { ImageSamples.png16(WITHIN_LIMIT, WITHIN_LIMIT, alpha = false) },
                Triple("ico-rgba16", FileFormat.Ico) { ImageSamples.ico16(WITHIN_LIMIT, WITHIN_LIMIT) },
                Triple("png-rgba16-small", FileFormat.Png) { small },
            )
        for ((name, format, make) in samples) {
            val bytes = make()
            val decoded = PlatformImageDecoder.decode(bytes, format, DecodeLimit.IMAGE) as ImageResult.Decoded
            val bitmap = decoded.bitmap
            val outcome = draw(bitmap)
            say(
                "16bit",
                "sample" to name,
                "config" to bitmap.config,
                "bitmap" to "${bitmap.width}x${bitmap.height}",
                "bytes" to bitmap.byteCount,
                "bytesPerPixel" to bytesPerPixel(bitmap),
                "draw" to outcome,
            )
            assertTrue(name, bitmap.config in listOf(Bitmap.Config.HARDWARE, Bitmap.Config.ARGB_8888))
            assertEquals(name, 4L, bytesPerPixel(bitmap))
            assertTrue(name, bitmap.byteCount <= DecodeTarget.DRAWABLE.bytes)
            assertEquals(name, "drawn", outcome)
            if (bitmap.width == SMALL_WIDTH) {
                val pixels = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                assertEquals(name, GREY_40, pixels.getPixel(SMALL_WIDTH - 1, SMALL_HEIGHT - 1))
                pixels.recycle()
            }
            bitmap.recycle()
        }
    }

    /** The low-RAM policy keeps an opaque 8-bit image at 4 bytes a pixel (not RGB_565). */
    @Test
    fun anOpaqueImageStaysFourBytesAPixel() {
        for (format in listOf(FileFormat.Jpeg, FileFormat.Png, FileFormat.Bmp)) {
            val bytes = ImageSamples.small(format, SMALL_WIDTH, SMALL_HEIGHT)
            val bitmap = (PlatformImageDecoder.decode(bytes, format, DecodeLimit.IMAGE) as ImageResult.Decoded).bitmap
            say("opaque", "format" to format, "config" to bitmap.config, "bytesPerPixel" to bytesPerPixel(bitmap))
            assertEquals("$format", 4L, bytesPerPixel(bitmap))
            bitmap.recycle()
        }
    }

    /** The bytes of one pixel of [bitmap]; a hardware bitmap does not name its pixel format. */
    private fun bytesPerPixel(bitmap: Bitmap): Long = bitmap.byteCount / (bitmap.width.toLong() * bitmap.height)

    /** A target larger than the drawable one, given to the public decode, is held to it. */
    @Test
    fun aTargetPastTheDrawableOneIsHeldToIt() {
        val bytes = ImageSamples.png(WITHIN_LIMIT, WITHIN_LIMIT)
        val viewer = Viewer.Image(FileFormat.Png, ImageDecoderKind.Platform)
        val result = ImageDecode.decode(bytes, viewer, target = DecodeTarget(Long.MAX_VALUE))
        val bitmap = (result as ImageResult.Decoded).bitmap
        say("held", "bitmap" to "${bitmap.width}x${bitmap.height}", "bytes" to bitmap.byteCount)
        assertEquals(DecodeTarget.DRAWABLE.sizeFor(WITHIN_LIMIT, WITHIN_LIMIT), bitmap.width to bitmap.height)
        assertTrue(bitmap.byteCount <= DecodeTarget.DRAWABLE.bytes)
        bitmap.recycle()
    }

    @Test
    fun aSmallerTargetGivesASmallerBitmapOfTheSameImage() {
        for (format in ImageSamples.formats) {
            if (!onThePlatform(format)) continue
            val bytes = ImageSamples.small(format, SMALL_WIDTH, SMALL_HEIGHT)
            val result = PlatformImageDecoder.decode(bytes, format, DecodeLimit.IMAGE, DecodeTarget(1200))
            val decoded = result as ImageResult.Decoded
            assertEquals("$format", SMALL_WIDTH to SMALL_HEIGHT, decoded.width to decoded.height)
            assertEquals("$format", 20 to 15, decoded.bitmap.width to decoded.bitmap.height)
            decoded.bitmap.recycle()
        }
    }

    @Test
    fun brokenBytesAreADecodeFailure() {
        val result = PlatformImageDecoder.decode(ByteArray(64) { 7 }, FileFormat.Png, DecodeLimit.IMAGE)
        assertEquals(ViewerFailure.DecodeFailed(FileFormat.Png), (result as ImageResult.Failed).failure)
    }

    /**
     * Records whether a screen's canvas draws a software bitmap of over 100 MiB. Android 10 refuses
     * it; later versions may draw it, so a viewer cannot count on either.
     */
    @Test
    fun aCanvasOfAndroidTenRefusesABitmapOfOverOneHundredMiB() {
        val bitmap = Bitmap.createBitmap(5200, 5200, Bitmap.Config.ARGB_8888)
        val outcome = draw(bitmap)
        say("draw", "bytes" to bitmap.allocationByteCount, "outcome" to outcome)
        bitmap.recycle()
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
            assertEquals("RuntimeException", outcome)
        } else {
            assertTrue(outcome, outcome == "drawn" || outcome == "RuntimeException")
        }
    }

    private fun onThePlatform(format: FileFormat): Boolean =
        ViewerDispatch.viewerOf("a.${format.extensions.first()}") == Viewer.Image(format, ImageDecoderKind.Platform)

    private fun describe(result: ImageResult): String =
        when (result) {
            is ImageResult.Decoded -> "${result.width}x${result.height}".also { result.bitmap.recycle() }
            is ImageResult.Failed -> result.failure.toString()
        }

    private companion object {
        const val TAG = "PlatformDecode"
        const val SMALL_WIDTH = 40
        const val SMALL_HEIGHT = 30

        /** Within the side limit on both sides, past the pixel limit in all. */
        const val OVER_PIXELS = 6400

        /** One past the side limit. */
        const val OVER_SIDE = 8193

        /** 6000 × 6000: within the pixel limit, past what a canvas of Android 10 draws. */
        const val WITHIN_LIMIT = 6000

        /** Opaque grey 0x40. */
        const val GREY_40 = 0xFF404040.toInt()
    }
}
