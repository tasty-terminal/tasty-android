package dev.tasty.android.ui.parts

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import dev.tasty.android.ui.TastyTokens as T

/** The line arithmetic of the editor's gutter. A line ends at a line feed; rows are what wrapping makes of it. */
internal object EditorLines {
    /** Digits the gutter always has room for. */
    const val LEAST_DIGITS = 3

    /** The offset in [text] where each line starts. A text always has one line, and one more per line feed. */
    fun starts(text: String): List<Int> {
        val starts = mutableListOf(0)
        for ((index, char) in text.withIndex()) {
            if (char == '\n') starts.add(index + 1)
        }
        return starts
    }

    /**
     * How many digits wide the gutter is for a text of [lines] lines: the digits of its largest
     * line number, and [LEAST_DIGITS] at least, so every number lines up and the text starts at
     * one place on every line.
     */
    fun gutterDigits(lines: Int): Int = maxOf(LEAST_DIGITS, lines.coerceAtLeast(1).toString().length)
}

/**
 * The multi-line editor, for a whole config file. The text is in the mono face at body size. A
 * gutter at the start numbers the lines. A long line wraps and its following rows have no number,
 * so a number always marks where a line starts; nothing scrolls sideways. The editor fills the
 * area it is given and scrolls in it, with the page's scroll lane at its end while part of the
 * text is out of view. In a place without a height of its own it is as tall as its text and does
 * not scroll. Typing, the caret, selecting and pasting are the system's.
 *
 * [placeholder] is shown while the text is empty. By default the keyboard neither corrects nor
 * capitalizes what is typed. While [readOnly], the text can be scrolled and selected but not changed.
 */
@Composable
fun Editor(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    keyboardOptions: KeyboardOptions =
        KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
    readOnly: Boolean = false,
) {
    val text = lineStyle(T.fontSizeBody, T.inputFg, family = T.fontMono)
    val number = lineStyle(T.fontSizeCaption, T.textMuted, family = T.fontMono)
    val measurer = rememberTextMeasurer()
    val starts = remember(value.text) { EditorLines.starts(value.text) }
    val digits = EditorLines.gutterDigits(starts.size)
    // One digit's width in the gutter's face: the mono face gives every digit the same.
    val digitWidth = remember(measurer, number) { measurer.measure("0", number).size.width }
    val gutter = with(LocalDensity.current) { (digitWidth * digits).toDp() } + T.spaceSm * 2
    val scroll = rememberScrollState()
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    PageScroll(modifier.fillMaxSize().background(T.inputBg), scroll) { least ->
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = least)
                .drawBehind {
                    // The gutter runs to the end of the editor.
                    drawRect(T.bgSidebar, size = Size(gutter.toPx(), size.height))
                    val rows = layout ?: return@drawBehind
                    val inset = T.spaceSm.toPx()
                    for ((index, start) in starts.withIndex()) {
                        if (start > rows.layoutInput.text.length) break
                        // The number sits on the first row of its line, in the middle of that row.
                        val row = rows.getLineForOffset(start)
                        val top = rows.getLineTop(row)
                        val bottom = rows.getLineBottom(row)
                        if (bottom < scroll.value) continue
                        // Without an area to scroll in, every row is in view.
                        if (scroll.viewportSize > 0 && top > scroll.value + scroll.viewportSize) break
                        val drawn = measurer.measure((index + 1).toString(), number)
                        drawText(
                            drawn,
                            topLeft =
                                Offset(
                                    gutter.toPx() - inset - drawn.size.width,
                                    top + (bottom - top - drawn.size.height) / 2,
                                ),
                        )
                    }
                },
        ) {
            CompositionLocalProvider(
                LocalTextSelectionColors provides TextSelectionColors(T.inputBorderFocus, T.selectionBg),
            ) {
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    readOnly = readOnly,
                    textStyle = text,
                    cursorBrush = SolidColor(T.textPrimary),
                    keyboardOptions = keyboardOptions,
                    onTextLayout = { layout = it },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = least)
                            .padding(start = gutter + T.spaceSm, end = T.spaceSm),
                    decorationBox = { field ->
                        Box {
                            if (value.text.isEmpty()) {
                                Text(text = placeholder, style = text.copy(color = T.inputPlaceholder))
                            }
                            field()
                        }
                    },
                )
            }
        }
    }
}
