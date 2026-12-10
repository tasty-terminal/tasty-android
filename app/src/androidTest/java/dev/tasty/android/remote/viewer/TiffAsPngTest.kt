package dev.tasty.android.remote.viewer

import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A TIFF resource of a document is answered as PNG, which a WebView can show. */
@RunWith(AndroidJUnit4::class)
class TiffAsPngTest {
    /** An uncompressed RGB TIFF of two by two pixels: red, green, blue and white. */
    private fun tiff(): ByteArray {
        val entries =
            listOf(
                // tag, type (3 short, 4 long), value
                Triple(256, 3, 2),
                Triple(257, 3, 2),
                Triple(258, 3, SAMPLES_AT),
                Triple(259, 3, 1),
                Triple(262, 3, 2),
                Triple(273, 4, PIXELS_AT),
                Triple(277, 3, 3),
                Triple(278, 3, 2),
                Triple(279, 4, PIXELS.size),
                Triple(284, 3, 1),
            )
        val buffer = ByteBuffer.allocate(PIXELS_AT + PIXELS.size).order(ByteOrder.LITTLE_ENDIAN)
        buffer
            .put('I'.code.toByte())
            .put('I'.code.toByte())
            .putShort(42)
            .putInt(8)
        buffer.putShort(entries.size.toShort())
        for ((tag, type, value) in entries) {
            buffer.putShort(tag.toShort()).putShort(type.toShort())
            // Bits per sample has three values, which stand at their offset.
            buffer.putInt(if (tag == 258) 3 else 1)
            if (type == 3 && tag != 258) buffer.putShort(value.toShort()).putShort(0) else buffer.putInt(value)
        }
        buffer.putInt(0)
        check(buffer.position() == SAMPLES_AT)
        repeat(3) { buffer.putShort(8) }
        buffer.put(PIXELS)
        return buffer.array()
    }

    @Test
    fun aTiffBecomesThePngOfTheSamePixels() {
        val png = checkNotNull(DocResources.tiffAsPng(tiff())) { "the TIFF gave no PNG" }
        val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
        assertEquals(2, bitmap.width)
        assertEquals(2, bitmap.height)
        assertEquals(Color.RED, bitmap.getPixel(0, 0))
        assertEquals(Color.GREEN, bitmap.getPixel(1, 0))
        assertEquals(Color.BLUE, bitmap.getPixel(0, 1))
        assertEquals(Color.WHITE, bitmap.getPixel(1, 1))
    }

    @Test
    fun whatIsNoTiffGivesNothing() {
        assertNull(DocResources.tiffAsPng(byteArrayOf(1, 2, 3, 4)))
    }

    private companion object {
        const val SAMPLES_AT = 8 + 2 + 10 * 12 + 4
        const val PIXELS_AT = SAMPLES_AT + 6

        // Red, green, blue and white, row by row.
        private const val PIXELS_HEX = "ff0000" + "00ff00" + "0000ff" + "ffffff"
        val PIXELS = ByteArray(PIXELS_HEX.length / 2) { PIXELS_HEX.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
