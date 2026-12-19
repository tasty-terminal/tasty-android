package dev.tasty.android.terminal

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import java.io.File
import kotlin.math.abs

/**
 * Text on the terminal's grid. Some vendors put a font of varying widths in the place of Android's
 * monospace, so neither the font nor the text it draws is trusted to keep the columns.
 */
internal object GridText {
    /** The system's monospace, or Android's own font file when the system's is not of one width. */
    val typeface: Typeface by lazy { firstFixed(sequenceOf(Typeface.MONOSPACE) + files()) }

    /** The first of [typefaces] whose characters all have one width, or else the first of them. */
    fun firstFixed(typefaces: Sequence<Typeface>): Typeface = typefaces.firstOrNull(::isFixed) ?: typefaces.first()

    fun isFixed(typeface: Typeface): Boolean {
        val paint = Paint().apply { this.typeface = typeface }
        paint.textSize = PROBE_SIZE
        val width = paint.measureText("M")
        return PROBES.all { abs(paint.measureText(it) - width) < TOLERANCE }
    }

    /**
     * Draws [text], one character to a cell of [cellWidth], from [left] on the baseline [y]: at once when
     * its width fits the cells, or else each character in the middle of its own cell.
     */
    fun draw(
        canvas: Canvas,
        text: String,
        left: Float,
        y: Float,
        cellWidth: Float,
        paint: Paint,
    ) {
        if (abs(paint.measureText(text) - text.length * cellWidth) < TOLERANCE) {
            canvas.drawText(text, left, y, paint)
            return
        }
        for (index in text.indices) {
            val room = cellWidth - paint.measureText(text, index, index + 1)
            canvas.drawText(text, index, index + 1, left + index * cellWidth + room / 2, y, paint)
        }
    }

    private fun files(): Sequence<Typeface> =
        FILES.asSequence().map(::File).filter(File::canRead).mapNotNull { file ->
            runCatching { Typeface.createFromFile(file) }.getOrNull()
        }

    private val FILES = listOf("/system/fonts/DroidSansMono.ttf", "/system/fonts/CutiveMono.ttf")
    private val PROBES = listOf("i", "1", ".", "W", " ")
    private const val PROBE_SIZE = 100f

    /** In pixels. */
    private const val TOLERANCE = 0.5f
}
