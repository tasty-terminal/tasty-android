package dev.tasty.android.terminal

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Symbols that Android's fonts lack are drawn with the bundled fonts, inside their cells. */
@RunWith(AndroidJUnit4::class)
class FallbackGlyphsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val glyphs = FallbackGlyphs(context, CELL_WIDTH, CELL_HEIGHT, BASELINE)

    @Test
    fun privateUseIconsComeFromTheIconFont() {
        val icons = context.resources.getFont(R.font.symbols_nerd_font_mono)
        for (icon in ICONS) assertEquals(name(icon), icons, glyphs.typefaceFor(icon))
    }

    @Test
    fun aSymbolEitherHasASystemGlyphOrABundledOne() {
        val system = Paint().apply { typeface = Typeface.MONOSPACE }
        for (symbol in SYMBOLS) {
            val text = String(Character.toChars(symbol))
            if (system.hasGlyph(text)) {
                assertNull(text, glyphs.typefaceFor(symbol))
            } else {
                assertNotNull("${name(symbol)} has no font", glyphs.typefaceFor(symbol))
            }
        }
    }

    @Test
    fun lettersStayWithTheSystem() {
        for (letter in listOf('a', '\uD55C', '\u6F22', '\u2500', '\u2588')) {
            assertNull("$letter", glyphs.typefaceFor(letter.code))
        }
    }

    @Test
    fun anIconStaysInItsCellAndLeavesThePaintAsItWas() {
        val paint = paint()
        val typeface = paint.typeface
        for (icon in ICONS) {
            val columns = inkedColumns(icon, paint)
            assertTrue("${name(icon)} draws something", columns.isNotEmpty())
            val cell = CELL_WIDTH.toInt()..(2 * CELL_WIDTH).toInt()
            assertTrue("${name(icon)} is at $columns, its cell at $cell", columns.all { it in cell })
        }
        assertEquals(typeface, paint.typeface)
        assertEquals(TEXT_SIZE, paint.textSize)
    }

    @Test
    fun aSeparatorFillsItsCell() {
        val bitmap = drawn(SEPARATOR, paint())
        // The arrow's straight side is the left edge of the cell, from its top to its bottom.
        val x = CELL_WIDTH.toInt()
        assertTrue(Color.alpha(bitmap.getPixel(x, 1)) > 0)
        assertTrue(Color.alpha(bitmap.getPixel(x, CELL_HEIGHT.toInt() - 2)) > 0)
    }

    /** A picture of a terminal with the symbols, for a look at their shapes. */
    @Test
    fun theTerminalDrawsTheSymbols() {
        val (view, session) = NoticeViews.open(context, context.resources.displayMetrics.widthPixels)
        try {
            val end = SystemClock.uptimeMillis() + WAIT_MS
            while (session.session == null) {
                check(SystemClock.uptimeMillis() < end) { "the shell did not start: ${session.status}" }
                SystemClock.sleep(STEP_MS)
            }
            checkNotNull(session.session).write("clear; printf '${octal(SCREEN)}'\n".toByteArray())
            val drawn = mutableListOf<String>()
            while (!drawn.containsAll(SHOWN)) {
                check(SystemClock.uptimeMillis() < end) { "the terminal did not draw the symbols: $drawn" }
                SystemClock.sleep(STEP_MS)
                drawn.clear()
                drawn += NoticeViews.draw(view).texts.map { it.text }
            }
            SystemClock.sleep(SETTLE_MS)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bitmap))
                val folder = File(context.getExternalFilesDir(null), "terminal-symbols").apply { mkdirs() }
                File(folder, "symbols.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        } finally {
            NoticeViews.close(session)
        }
    }

    /** [text] with its non-ASCII bytes as printf escapes: the shell's line editor drops 4-byte characters. */
    private fun octal(text: String) =
        text.toByteArray().joinToString("") {
            val byte = it.toInt() and 0xFF
            if (byte < 0x80) byte.toChar().toString() else "\\" + byte.toString(8)
        }

    private fun name(codePoint: Int) = "U+" + codePoint.toString(16).uppercase()

    private fun paint() =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.MONOSPACE
            textSize = TEXT_SIZE
            color = Color.WHITE
        }

    /** [codePoint] drawn in the second of three cells. */
    private fun drawn(
        codePoint: Int,
        paint: Paint,
    ): Bitmap {
        val bitmap = Bitmap.createBitmap((3 * CELL_WIDTH).toInt(), CELL_HEIGHT.toInt(), Bitmap.Config.ARGB_8888)
        val text = String(Character.toChars(codePoint))
        assertTrue(glyphs.draw(Canvas(bitmap), text, codePoint, 1, CELL_WIDTH, 0f, paint))
        return bitmap
    }

    private fun inkedColumns(
        codePoint: Int,
        paint: Paint,
    ): List<Int> {
        val bitmap = drawn(codePoint, paint)
        return (0 until bitmap.width).filter { x ->
            (0 until bitmap.height).any { y -> Color.alpha(bitmap.getPixel(x, y)) > 0 }
        }
    }

    private companion object {
        const val CELL_WIDTH = 24f
        const val CELL_HEIGHT = 48f
        const val BASELINE = 37f
        const val TEXT_SIZE = 40f
        const val WAIT_MS = 10_000L
        const val STEP_MS = 50L
        const val SETTLE_MS = 500L

        // A symbol, and a symbol and an icon past U+FFFF.
        val SHOWN = listOf("\u23F5", "\uD83D\uDF80", "\uDB80\uDE4B")
        const val SEPARATOR = 0xE0B0

        // A branch, a separator, a folder of Font Awesome, a mark of Octicons and one of Material Design.
        val ICONS = listOf(0xE0A0, SEPARATOR, 0xF07B, 0xF418, 0xF024B)

        // Media and power symbols, an arrow of the supplement and a block of the legacy computing set.
        val SYMBOLS = listOf(0x23F4, 0x23F5, 0x23F6, 0x23F7, 0x23FB, 0x2700, 0x2B60, 0x1F780, 0x1F800, 0x1FB00)

        const val SCREEN =
            "\u23F5\u23F5 bypass permissions on\\n" +
                "\u23F4\u23F5\u23F6\u23F7 \u23FB \u2700 \u2B60 \uD83D\uDF80 \uD83E\uDC00 \uD83E\uDF00\\n" +
                "\\033[44m main \uE0A0 \\033[0;34m\uE0B0\\033[0m \uF07B src \uF418 \uDB80\uDE4B dir\\n" +
                "\u2500\u2588 \uD55C\uAE00 \u276F \u2714\\n"
    }
}
