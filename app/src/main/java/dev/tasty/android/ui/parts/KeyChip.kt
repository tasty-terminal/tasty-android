package dev.tasty.android.ui.parts

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.ui.TastyTokens as T

/**
 * One key combination as a chip, such as `Alt+Shift+W`: one chip per combination, never one cap
 * per key. [label] is the combination's names joined by `+`; with [held] the keys are still down
 * and a `+…` follows. The names are values and are not translated.
 */
@Composable
fun KeyChip(
    label: String,
    modifier: Modifier = Modifier,
    held: Boolean = false,
) {
    val shape = RoundedCornerShape(T.kbdRadius)
    val text =
        buildAnnotatedString {
            label.split('+').forEachIndexed { index, name ->
                if (index > 0) withStyle(SpanStyle(color = T.kbdPlusFg)) { append("+") }
                append(name)
            }
            if (held) withStyle(SpanStyle(color = T.kbdPlusFg)) { append("+…") }
        }
    Text(
        text = text,
        modifier =
            modifier
                .background(T.kbdBg, shape)
                .border(T.borderWidth, T.kbdBorder, shape)
                .padding(horizontal = T.spaceXs),
        color = T.kbdFg,
        fontSize = T.fontSizeCaption,
        fontFamily = T.fontMono,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Clip,
    )
}

/**
 * The keys of one action at a row's end: the first as a chip, then `+N` when there are N more.
 * With none, [none] in secondary ink. [more] gives the words of `+N`.
 */
@Composable
fun KeyChips(
    chords: List<KeyChord>,
    none: String,
    more: @Composable (Int) -> String,
) {
    if (chords.isEmpty()) {
        RowValue(none)
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(T.spaceXs)) {
        KeyChip(chords.first().label)
        if (chords.size > 1) {
            Text(
                more(chords.size - 1),
                color = T.textSecondary,
                fontSize = T.fontSizeCaption,
                fontFamily = T.fontMono,
                maxLines = 1,
            )
        }
    }
}

/**
 * The field a key combination is recorded in: the input popup's field, focused, that shows the
 * keys held so far ([held], `Ctrl+Alt`) as a chip, or [hint] while nothing is held. With [lost]
 * the keyboard went away: no focus ring, and the hint in disabled ink.
 */
@Composable
fun RecordField(
    hint: String,
    held: String?,
    lost: Boolean,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(T.inputRadius)
    Box(
        modifier
            .fillMaxWidth()
            .height(T.androidPopupRowHeight)
            .background(T.inputBg, shape)
            .border(
                if (lost) T.borderWidth else T.borderWidth * 2,
                if (lost) T.inputBorder else T.inputBorderFocus,
                shape,
            ).padding(horizontal = T.inputPaddingX)
            .semantics { contentDescription = hint },
        contentAlignment = Alignment.Center,
    ) {
        if (held != null) {
            KeyChip(held, held = true)
        } else {
            Text(
                hint,
                color = if (lost) T.textDisabled else T.inputPlaceholder,
                fontSize = T.androidPopupFontSize,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
