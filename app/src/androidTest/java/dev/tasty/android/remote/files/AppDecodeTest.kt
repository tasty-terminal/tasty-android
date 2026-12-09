package dev.tasty.android.remote.files

import android.graphics.Color
import android.os.Build
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The app's own decoder on a device, and the dispatch that sends each format of the table to its
 * decoder. The log lines (tag [TAG]) record the native heap's growth when a size is refused.
 */
@RunWith(AndroidJUnit4::class)
class AppDecodeTest {
    private fun say(
        label: String,
        vararg fields: Pair<String, Any?>,
    ) {
        val parts = listOf("api=${Build.VERSION.SDK_INT}", label) + fields.map { "${it.first}=${it.second}" }
        Log.i(TAG, parts.joinToString(" "))
    }

    @Test
    fun everyImageFormatOfTheTableDecodesThroughItsViewer() {
        for (format in ImageSamples.formats) {
            val viewer = ViewerDispatch.viewerOf("a.${format.extensions.first()}") as Viewer.Image
            val bytes = ImageSamples.small(format, SMALL_WIDTH, SMALL_HEIGHT)
            val result = ImageDecode.decode(bytes, viewer)
            say("dispatch", "format" to format, "decoder" to viewer.decoder, "result" to describe(result))
            val decoded = result as ImageResult.Decoded
            assertEquals("$format", SMALL_WIDTH to SMALL_HEIGHT, decoded.width to decoded.height)
            assertEquals("$format", SMALL_WIDTH to SMALL_HEIGHT, decoded.bitmap.width to decoded.bitmap.height)
            decoded.bitmap.recycle()
        }
    }

    @Test
    fun theAppDecoderCopiesEveryRowOfAGreyTiff() {
        val bytes = ImageSamples.small(FileFormat.Tiff, SMALL_WIDTH, SMALL_HEIGHT)
        val decoded = AppImageDecoder.decode(bytes, FileFormat.Tiff, DecodeLimit.IMAGE) as ImageResult.Decoded
        val right = SMALL_WIDTH - 1
        val bottom = SMALL_HEIGHT - 1
        for ((x, y) in listOf(0 to 0, right to 0, 0 to bottom, right to bottom)) {
            assertEquals("$x,$y", GREY_40, decoded.bitmap.getPixel(x, y))
        }
        decoded.bitmap.recycle()
    }

    @Test
    fun aTiffTallerThanOneCopyStepKeepsItsRows() {
        // 300 rows of 1000 pixels: past one copy step of about 1 MiB, so the copy takes two steps.
        val bytes = ImageSamples.small(FileFormat.Tiff, 1000, 300)
        val decoded = AppImageDecoder.decode(bytes, FileFormat.Tiff, DecodeLimit.IMAGE) as ImageResult.Decoded
        assertEquals(GREY_40, decoded.bitmap.getPixel(999, 299))
        assertEquals(GREY_40, decoded.bitmap.getPixel(0, 263))
        decoded.bitmap.recycle()
    }

    @Test
    fun aJpegCompressedTiffIsDecodedInRust() {
        val bytes = ImageSamples.tiffJpeg(JPEG_WIDTH, JPEG_HEIGHT)
        val result = AppImageDecoder.decode(bytes, FileFormat.Tiff, DecodeLimit.IMAGE)
        say("jpeg-tiff", "bytes" to bytes.size, "result" to describe(result))
        val decoded = result as ImageResult.Decoded
        assertEquals(JPEG_WIDTH to JPEG_HEIGHT, decoded.width to decoded.height)
        assertEquals(JPEG_WIDTH to JPEG_HEIGHT, decoded.bitmap.width to decoded.bitmap.height)
        assertEquals(0xFF, Color.alpha(decoded.bitmap.getPixel(JPEG_WIDTH - 1, JPEG_HEIGHT - 1)))
        decoded.bitmap.recycle()
    }

    @Test
    fun aJpegCompressedTiffWhoseAdobeSegmentNamesNoTransformIsDecodedInRust() {
        val bytes = ImageSamples.tiffJpegAdobe(JPEG_WIDTH, JPEG_HEIGHT)
        val result = AppImageDecoder.decode(bytes, FileFormat.Tiff, DecodeLimit.IMAGE)
        say("jpeg-tiff-adobe", "bytes" to bytes.size, "result" to describe(result))
        val decoded = result as ImageResult.Decoded
        assertEquals(JPEG_WIDTH to JPEG_HEIGHT, decoded.width to decoded.height)
        // The same pixels as the same JPEG without the segment.
        val plain = ImageSamples.tiffJpeg(JPEG_WIDTH, JPEG_HEIGHT)
        val expected = AppImageDecoder.decode(plain, FileFormat.Tiff, DecodeLimit.IMAGE) as ImageResult.Decoded
        val right = JPEG_WIDTH - 1
        val bottom = JPEG_HEIGHT - 1
        for ((x, y) in listOf(0 to 0, right to 0, 0 to bottom, right to bottom, 37 to 21)) {
            assertEquals("$x,$y", expected.bitmap.getPixel(x, y), decoded.bitmap.getPixel(x, y))
        }
        expected.bitmap.recycle()
        decoded.bitmap.recycle()
    }

    @Test
    fun aTiffPastTheTargetIsScaledDownInRust() {
        val bytes = ImageSamples.tiffPacked(5200, 5200)
        val decoded = AppImageDecoder.decode(bytes, FileFormat.Tiff, DecodeLimit.IMAGE) as ImageResult.Decoded
        val bitmap = decoded.bitmap
        say("target", "named" to "${decoded.width}x${decoded.height}", "bitmap" to "${bitmap.width}x${bitmap.height}")
        assertEquals(5200 to 5200, decoded.width to decoded.height)
        assertEquals(DecodeTarget.DRAWABLE.sizeFor(5200, 5200), bitmap.width to bitmap.height)
        assertTrue(bitmap.byteCount <= DecodeTarget.DRAWABLE.bytes)
        assertEquals(GREY_40, bitmap.getPixel(bitmap.width - 1, bitmap.height - 1))
        bitmap.recycle()
        val small = ImageSamples.small(FileFormat.Tiff, SMALL_WIDTH, SMALL_HEIGHT)
        val smaller = AppImageDecoder.decode(small, FileFormat.Tiff, DecodeLimit.IMAGE, DecodeTarget(1200))
        val scaled = (smaller as ImageResult.Decoded).bitmap
        assertEquals(20 to 15, scaled.width to scaled.height)
        assertEquals(GREY_40, scaled.getPixel(10, 7))
        scaled.recycle()
    }

    /** A target larger than the drawable one, given to the public decode, is held to it. */
    @Test
    fun aTargetPastTheDrawableOneIsHeldToIt() {
        val bytes = ImageSamples.tiffPacked(5200, 5200)
        val viewer = Viewer.Image(FileFormat.Tiff, ImageDecoderKind.App)
        val result = ImageDecode.decode(bytes, viewer, target = DecodeTarget(Long.MAX_VALUE))
        val bitmap = (result as ImageResult.Decoded).bitmap
        assertEquals(DecodeTarget.DRAWABLE.sizeFor(5200, 5200), bitmap.width to bitmap.height)
        assertTrue(bitmap.byteCount <= DecodeTarget.DRAWABLE.bytes)
        bitmap.recycle()
    }

    @Test
    fun theAppDecoderRefusesATiffPastTheLimitBeforeItsPixels() {
        val cases =
            listOf(
                OVER_PIXELS to OVER_PIXELS to DecodeExcess.Pixels,
                OVER_SIDE to 8 to DecodeExcess.Side,
                8 to OVER_SIDE to DecodeExcess.Side,
            )
        for ((size, excess) in cases) {
            val (width, height) = size
            val bytes = ImageSamples.header(FileFormat.Tiff, width, height)
            System.gc()
            val before = Debug.getNativeHeapAllocatedSize()
            val result = AppImageDecoder.decode(bytes, FileFormat.Tiff, DecodeLimit.IMAGE)
            val grew = Debug.getNativeHeapAllocatedSize() - before
            say("limit", "named" to "${width}x$height", "result" to describe(result), "nativeGrewKiB" to grew / 1024)
            assertEquals(
                "${width}x$height",
                ViewerFailure.DecodeTooLarge(width.toLong(), height.toLong(), excess, DecodeLimit.IMAGE),
                (result as ImageResult.Failed).failure,
            )
            assertTrue("grew $grew", grew < 16L * 1024 * 1024)
        }
    }

    @Test
    fun brokenBytesAreADecodeFailureOfTheAppDecoder() {
        val cut = ImageSamples.small(FileFormat.Tiff, SMALL_WIDTH, SMALL_HEIGHT).copyOf(100)
        for (bytes in listOf(ByteArray(64) { 7 }, cut, ByteArray(0))) {
            val result = AppImageDecoder.decode(bytes, FileFormat.Tiff, DecodeLimit.IMAGE)
            assertEquals(ViewerFailure.DecodeFailed(FileFormat.Tiff), (result as ImageResult.Failed).failure)
        }
    }

    @Test
    fun theAppDecoderOpensOnlyItsOwnFormats() {
        val bytes = ImageSamples.small(FileFormat.Png, SMALL_WIDTH, SMALL_HEIGHT)
        val result = AppImageDecoder.decode(bytes, FileFormat.Png, DecodeLimit.IMAGE)
        assertEquals(ViewerFailure.DecodeFailed(FileFormat.Png), (result as ImageResult.Failed).failure)
    }

    private fun describe(result: ImageResult): String =
        when (result) {
            is ImageResult.Decoded -> "${result.width}x${result.height}"
            is ImageResult.Failed -> result.failure.toString()
        }

    private companion object {
        const val TAG = "AppDecode"
        const val SMALL_WIDTH = 40
        const val SMALL_HEIGHT = 30

        /** A JPEG-compressed TIFF: 4:2:0 blocks of 16, with a part block on each side. */
        const val JPEG_WIDTH = 72
        const val JPEG_HEIGHT = 40

        /** The grey of the TIFF samples (0x40), opaque. */
        const val GREY_40 = 0xFF404040.toInt()

        /** Within the side limit on both sides, past the pixel limit in all. */
        const val OVER_PIXELS = 6400

        /** One past the side limit. */
        const val OVER_SIDE = 8193
    }
}
