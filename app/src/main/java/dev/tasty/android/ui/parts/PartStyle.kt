package dev.tasty.android.ui.parts

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.TextUnit
import dev.tasty.android.ui.TastyTokens as T

/**
 * The style of a line of UI text. Its line box is `line-height-ui` tall with the type in its
 * middle, on the first and last line too, so two lines stack to the same height everywhere.
 */
internal fun lineStyle(
    size: TextUnit,
    color: Color,
    weight: FontWeight = FontWeight.Normal,
    family: FontFamily = T.fontUi,
): TextStyle =
    TextStyle(
        color = color,
        fontSize = size,
        fontWeight = weight,
        fontFamily = family,
        lineHeight = T.lineHeightUi,
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
    )

/** How a line of text is drawn and where it is cut when it does not fit. */
enum class LineKind {
    /** The UI face, cut at its end. */
    Plain,

    /** The mono face, cut at its end: a key name, a host name. */
    Mono,

    /** The mono face, cut at its start, so the last part of a path stays in view. */
    Path,
}

/** True inside a list row while a finger is on it. Marks and end values take their pressed ink. */
val LocalRowPressed = compositionLocalOf { false }

/** A rule of one border width inside the top edge. */
internal fun Modifier.topRule(color: Color): Modifier =
    drawBehind {
        val y = T.borderWidth.toPx() / 2
        drawLine(color, Offset(0f, y), Offset(size.width, y), T.borderWidth.toPx())
    }

/** A rule of one border width inside the bottom edge. */
internal fun Modifier.bottomRule(color: Color): Modifier =
    drawBehind {
        val y = size.height - T.borderWidth.toPx() / 2
        drawLine(color, Offset(0f, y), Offset(size.width, y), T.borderWidth.toPx())
    }
