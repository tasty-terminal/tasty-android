package dev.tasty.android.remote.viewer

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import dev.tasty.android.ui.TastyTokens
import java.util.Locale

/**
 * The images the app answers in place of an image a page did not get. Both are SVG, drawn with the
 * design tokens of the app's theme (Mocha): the code ground (`md-code-bg`, which is
 * `surface-raised`), a dashed `accent-danger` edge of `border-width` with `radius` corners, and
 * the image glyph (the app's `image` icon) in `accent-danger-raised`.
 */
object DocPlaceholder {
    /** The type both images are answered as. */
    const val MIME = "image/svg+xml"

    /**
     * The placeholder of an HTML or SVG page: the image a request for an image lost with the
     * connection gets in answer. It has no width, height or ratio of its own, so it takes the size
     * the page gives the place (an `img` box, an SVG image, a background area, whatever its size,
     * cover, contain or repeat), or the WebView's default size of an object when the page gives
     * none. Its glyph, at `icon-size-lg`, repeats every `android-doc-placeholder-cell` from the
     * top left, so any part of it a cell wide and high shows a whole glyph. It has no words.
     */
    val lostImage: ByteArray by lazy { lostImageSvg().toByteArray(Charsets.UTF_8) }

    /** The text of [lostImage]. */
    fun lostImageSvg(): String {
        val cell = px(TastyTokens.androidDocPlaceholderCell)
        val icon = px(TastyTokens.iconSizeLg)
        val inset = (cell - icon) / 2
        val edge = px(TastyTokens.borderWidth)
        return buildString {
            append("<svg xmlns=\"http://www.w3.org/2000/svg\">")
            append("<defs><pattern id=\"g\" x=\"0\" y=\"0\" width=\"$cell\" height=\"$cell\"")
            append(" patternUnits=\"userSpaceOnUse\">")
            append(glyph(inset, inset, icon))
            append("</pattern></defs>")
            append("<rect width=\"100%\" height=\"100%\" fill=\"${hex(TastyTokens.surfaceRaised)}\"/>")
            append("<rect width=\"100%\" height=\"100%\" fill=\"url(#g)\"/>")
            // The stroke is centred on the edge of the image, which cuts off its outer half: twice
            // the width draws the edge at the border width.
            append("<rect width=\"100%\" height=\"100%\" rx=\"${px(TastyTokens.radius)}\" fill=\"none\"")
            append(" stroke=\"${hex(TastyTokens.accentDanger)}\" stroke-width=\"${edge * 2}\"")
            append(" stroke-dasharray=\"${edge * DASH} ${edge * DASH}\"/>")
            append("</svg>")
        }
    }

    /**
     * The failed image box of a Markdown page (the desktop viewer's, drawn by the app as an image
     * since a Markdown page runs no script): on the code ground with the dashed edge, the image
     * glyph at `icon-size-md`, [words] in semibold `accent-danger-raised` and [address], as the
     * page gives it, in mono `text-muted-raised`. An image cannot wrap its words: the box is as
     * wide as one line of them (measured roughly from their characters), and the page's
     * style scales it down to the column.
     */
    fun failedImage(
        words: String,
        address: String,
    ): ByteArray = failedImageSvg(words, address).toByteArray(Charsets.UTF_8)

    /** The text of [failedImage]. */
    fun failedImageSvg(
        words: String,
        address: String,
    ): String {
        val padX = px(TastyTokens.spaceSm)
        val padY = px(TastyTokens.spaceXs)
        val gap = px(TastyTokens.spaceXs)
        val icon = px(TastyTokens.iconSizeMd)
        val line = Math.round(FONT_SIZE * LEADING).toInt()
        val height = padY * 2 + maxOf(icon, line)
        val wordsX = padX + icon + gap
        val wordsWidth = advance(words, SANS_ADVANCE)
        val addressX = wordsX + wordsWidth + gap
        val addressWidth = advance(address, MONO_ADVANCE)
        val width = addressX + addressWidth + padX
        val baseline = height / 2 + Math.round(FONT_SIZE * BASELINE).toInt()
        val edge = px(TastyTokens.borderWidth)
        return buildString {
            append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"$width\" height=\"$height\"")
            append(" viewBox=\"0 0 $width $height\">")
            val half = edge / 2.0
            append("<rect x=\"$half\" y=\"$half\" width=\"${width - edge}\" height=\"${height - edge}\"")
            append(" rx=\"${px(TastyTokens.radius)}\" fill=\"${hex(TastyTokens.surfaceRaised)}\"")
            append(" stroke=\"${hex(TastyTokens.accentDanger)}\" stroke-width=\"$edge\"")
            append(" stroke-dasharray=\"${edge * DASH} ${edge * DASH}\"/>")
            append(glyph(padX, (height - icon) / 2, icon))
            append("<text x=\"$wordsX\" y=\"$baseline\" font-family=\"sans-serif\" font-size=\"$FONT_SIZE\"")
            append(" font-weight=\"${TastyTokens.fontWeightSemibold.weight}\"")
            append(" fill=\"${hex(TastyTokens.accentDangerRaised)}\">")
            append(escape(words))
            append("</text>")
            append("<text x=\"$addressX\" y=\"$baseline\" font-family=\"monospace\" font-size=\"$FONT_SIZE\"")
            append(" fill=\"${hex(TastyTokens.textMutedRaised)}\">")
            append(escape(address))
            append("</text>")
            append("</svg>")
        }
    }

    /**
     * The rough width of [text] on one line at [FONT_SIZE]: [narrow] ems for a character, and a
     * whole em for one from [WIDE_FROM] on, where Korean, Japanese and Chinese are.
     */
    private fun advance(
        text: String,
        narrow: Double,
    ): Int {
        val ems = text.codePoints().toArray().sumOf { if (it < WIDE_FROM) narrow else 1.0 }
        return Math.ceil(ems * FONT_SIZE).toInt()
    }

    /** The name of [failedIcon] among the files the app makes for a Markdown page. */
    const val FAILED_ICON = "image-failed.svg"

    /**
     * The image glyph of the failed image box the renderer writes in a Markdown page, at
     * `icon-size-md` in `accent-danger-raised`: the app's style draws it from this file.
     */
    fun failedIcon(): ByteArray {
        val size = px(TastyTokens.iconSizeMd)
        val svg =
            "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"$size\" height=\"$size\"" +
                " viewBox=\"0 0 $size $size\">" + glyph(0, 0, size) + "</svg>"
        return svg.toByteArray(Charsets.UTF_8)
    }

    /** The image glyph, [size] wide, with its top left at ([x], [y]). */
    private fun glyph(
        x: Int,
        y: Int,
        size: Int,
    ): String =
        "<g transform=\"translate($x $y) scale(${size / GLYPH.toDouble()})\" fill=\"none\"" +
            " stroke=\"${hex(TastyTokens.accentDangerRaised)}\" stroke-width=\"2\" stroke-linecap=\"round\"" +
            " stroke-linejoin=\"round\">$GLYPH_SHAPES</g>"

    /** [dp] as CSS pixels, one to one. */
    private fun px(dp: Dp): Int = Math.round(dp.value)

    /** [color], which is opaque, as `#rrggbb`. */
    internal fun hex(color: Color): String {
        val argb = color.toArgb()
        check(argb ushr ALPHA_SHIFT == OPAQUE) { "not an opaque color" }
        return String.format(Locale.ROOT, "#%06x", argb and RGB_MASK)
    }

    /** [text] for XML character data. */
    internal fun escape(text: String): String =
        buildString(text.length) {
            for (c in text) {
                when (c) {
                    '&' -> append("&amp;")

                    '<' -> append("&lt;")

                    '>' -> append("&gt;")

                    '"' -> append("&quot;")

                    '\'' -> append("&#39;")

                    // A character XML does not allow cannot stand in the text.
                    in NOT_XML -> append(REPLACEMENT)

                    else -> append(c)
                }
            }
        }

    /** The app's `image` icon (from Lucide's), in its 24 unit box. */
    private const val GLYPH = 24
    private const val GLYPH_SHAPES =
        "<rect x=\"3\" y=\"3\" width=\"18\" height=\"18\" rx=\"2\"/><circle cx=\"9\" cy=\"9\" r=\"2\"/>" +
            "<path d=\"m21 15-5-5L5 21\"/>"

    /** A dash and a gap of the edge, in border widths, as a dashed border draws them. */
    private const val DASH = 3

    /**
     * The body size of a Markdown page (`font-size-max`) and its leading; the rough advance of a
     * character, in ems, and where the baseline sits under the middle of the line.
     */
    private const val FONT_SIZE = 14
    private const val LEADING = 1.6
    private const val SANS_ADVANCE = 0.6
    private const val MONO_ADVANCE = 0.6
    private const val BASELINE = 0.35

    /** The first character of the Hangul Jamo; the wide scripts come from here on. */
    private const val WIDE_FROM = 0x1100

    private const val ALPHA_SHIFT = 24
    private const val RGB_MASK = 0xFFFFFF
    private const val OPAQUE = 0xFF

    /** The characters XML 1.0 does not allow: below the space but tab, line feed and return, and two more. */
    private val NOT_XML: Set<Char> =
        ('\u0000'..'\u001F').toSet() - setOf('\t', '\n', '\r') + setOf('\uFFFE', '\uFFFF')

    private const val REPLACEMENT = '\uFFFD'
}
