package dev.tasty.android.terminal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import io.github.tasty_terminal.tasty.R

/**
 * Draws the symbols that the system's fonts lack with fonts the app bundles: Noto Sans Symbols 2 for
 * Unicode symbols and Symbols Nerd Font for the icons of prompts and editors. Text the system can draw is
 * left to it.
 */
internal class FallbackGlyphs(
    context: Context,
    private val cellWidth: Float,
    private val cellHeight: Float,
    private val baseline: Float,
) {
    private val symbols = context.resources.getFont(R.font.noto_sans_symbols2)
    private val icons = context.resources.getFont(R.font.symbols_nerd_font_mono)
    private val system = Paint().apply { typeface = Typeface.MONOSPACE }
    private val symbolsProbe = Paint().apply { typeface = symbols }
    private val iconsProbe = Paint().apply { typeface = icons }
    private val typefaces = HashMap<Int, Typeface?>()
    private val separators = HashMap<Int, Path>()
    private val bounds = RectF()

    /** The bundled font that draws [codePoint], or null when the system draws it or no font can. */
    fun typefaceFor(codePoint: Int): Typeface? {
        if (codePoint < FIRST_SYMBOL) return null
        // Not getOrPut: it would look up a null again each time.
        if (codePoint !in typefaces) typefaces[codePoint] = find(codePoint)
        return typefaces[codePoint]
    }

    private fun find(codePoint: Int): Typeface? {
        val text = String(Character.toChars(codePoint))
        // Programs mean the Nerd Font icons by the private use code points, whatever a vendor put there.
        if (Character.getType(codePoint) == Character.PRIVATE_USE.toInt() && iconsProbe.hasGlyph(text)) return icons
        return when {
            system.hasGlyph(text) -> null
            symbolsProbe.hasGlyph(text) -> symbols
            iconsProbe.hasGlyph(text) -> icons
            else -> null
        }
    }

    /**
     * Draws [text], one character of [codePoint] in [cells] cells, if a bundled font has to; returns false
     * when it is the system's to draw. [left] and [top] are the corner of its first cell.
     */
    fun draw(
        canvas: Canvas,
        text: String,
        codePoint: Int,
        cells: Int,
        left: Float,
        top: Float,
        paint: Paint,
    ): Boolean {
        val typeface = typefaceFor(codePoint) ?: return false
        val savedTypeface = paint.typeface
        val savedSize = paint.textSize
        paint.typeface = typeface
        if (codePoint in SEPARATORS) {
            drawSeparator(canvas, text, codePoint, left, top, paint)
        } else {
            drawFitted(canvas, text, cells * cellWidth, left, top, paint)
        }
        paint.typeface = savedTypeface
        paint.textSize = savedSize
        return true
    }

    /** Draws [text] in the middle of [room], made smaller when it is wider. */
    private fun drawFitted(
        canvas: Canvas,
        text: String,
        room: Float,
        left: Float,
        top: Float,
        paint: Paint,
    ) {
        val size = paint.textSize
        val width = paint.measureText(text)
        val scale = if (width > room) room / width else 1f
        paint.textSize = size * scale
        // A smaller symbol keeps its middle where the full size has it.
        val lift = (1f - scale) * size * MIDDLE_OF_SYMBOL
        canvas.drawText(text, left + (room - width * scale) / 2, top + baseline - lift, paint)
    }

    /** Stretches a Powerline separator over its whole cell, so that it meets the colors on both sides. */
    private fun drawSeparator(
        canvas: Canvas,
        text: String,
        codePoint: Int,
        left: Float,
        top: Float,
        paint: Paint,
    ) {
        val shape =
            separators.getOrPut(codePoint) {
                Path().also { path ->
                    paint.getTextPath(text, 0, text.length, 0f, 0f, path)
                    path.computeBounds(bounds, true)
                    val cell = RectF(0f, 0f, cellWidth, cellHeight)
                    path.transform(Matrix().apply { setRectToRect(bounds, cell, Matrix.ScaleToFit.FILL) })
                }
            }
        canvas.translate(left, top)
        canvas.drawPath(shape, paint)
        canvas.translate(-left, -top)
    }

    private companion object {
        // The system has every letter before the first symbols.
        const val FIRST_SYMBOL = 0x2000

        // The Powerline arrows, half circles, slopes and their thin lines.
        val SEPARATORS = 0xE0B0..0xE0BF

        // The middle of a symbol over the baseline, as a part of the text size.
        const val MIDDLE_OF_SYMBOL = 0.35f
    }
}
