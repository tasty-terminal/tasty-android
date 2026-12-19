package dev.tasty.android.terminal

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Typeface
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Characters stay in their columns, under the cursor's, whatever font the device has for monospace. */
@RunWith(AndroidJUnit4::class)
class GridTextTest {
    private fun drawn(
        text: String,
        font: Typeface,
    ): List<DrawnText> {
        val paint = Paint().apply { typeface = font }
        paint.textSize = TEXT_SIZE
        val canvas = RecordingCanvas(Bitmap.createBitmap(BITMAP_WIDTH, BITMAP_HEIGHT, Bitmap.Config.ARGB_8888))
        GridText.draw(canvas, text, LEFT, TEXT_SIZE, paint.measureText("M"), paint)
        return canvas.texts
    }

    @Test
    fun aFontOfVaryingWidthsIsPassedOver() {
        assertFalse(GridText.isFixed(Typeface.SANS_SERIF))
        assertTrue(GridText.isFixed(GridText.typeface))
        val picked = GridText.firstFixed(sequenceOf(Typeface.SANS_SERIF, GridText.typeface))
        assertEquals(GridText.typeface, picked)
        assertEquals(Typeface.SANS_SERIF, GridText.firstFixed(sequenceOf(Typeface.SANS_SERIF, Typeface.SERIF)))
    }

    @Test
    fun thinCharactersOfSuchAFontKeepTheirColumns() {
        val cell = Paint().apply { typeface = Typeface.SANS_SERIF }.also { it.textSize = TEXT_SIZE }.measureText("M")
        val texts = drawn(THIN, Typeface.SANS_SERIF)
        assertEquals(THIN.map { it.toString() }, texts.map { it.text })
        texts.forEachIndexed { column, text ->
            assertEquals(LEFT + (column + 0.5f) * cell, text.left + text.width / 2, 0.01f)
        }
    }

    @Test
    fun textOfOneWidthIsDrawnAtOnce() {
        assertEquals(listOf(THIN), drawn(THIN, GridText.typeface).map { it.text })
    }

    private companion object {
        const val THIN = "1111.iil1"
        const val TEXT_SIZE = 40f
        const val LEFT = 10f
        const val BITMAP_WIDTH = 600
        const val BITMAP_HEIGHT = 60
    }
}
