package dev.tasty.android.ui.parts

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import dev.tasty.android.ui.TastyTokens as T

/** The kinds of [DiffRow]s: a hunk header, an added line, a removed line, a context line. */
enum class DiffRowKind(
    internal val fill: Color?,
    internal val ink: Color,
    internal val numberInk: Color,
    internal val sign: String,
) {
    Hunk(T.gitDiffHunkBg, T.accentInfoRaised, T.textMutedRaised, ""),
    Added(T.gitDiffAddBg, T.accentSuccessRaised, T.textMutedRaised, "+"),
    Removed(T.gitDiffDelBg, T.accentDangerRaised, T.textMutedRaised, "-"),
    Context(null, T.textPrimary, T.textMuted, ""),
}

/**
 * One row of [DiffLines]: its [kind], its [text] as Git gave it, and its line numbers on the old
 * and the new side. An added line has no old number and a removed line no new one; a hunk header
 * has neither.
 */
data class DiffRow(
    val kind: DiffRowKind,
    val text: String,
    val old: Int? = null,
    val new: Int? = null,
)

/** The least digits a number column of [DiffLines] holds. */
private const val MIN_DIGITS = 3

/**
 * The digits of the number columns for [rows]: those of the largest number, three at least, so
 * the text starts at one place on every line of a file.
 */
fun diffDigits(rows: List<DiffRow>): Int =
    maxOf(MIN_DIGITS, rows.maxOfOrNull { maxOf(it.old ?: 0, it.new ?: 0) }?.toString()?.length ?: 0)

/**
 * One row of the diff lines of a file: a hunk header across the number columns, then each
 * line with its old and new numbers in two columns, a sign column (`+`, `-` or nothing, so a
 * line's kind never rests on color alone) and the text in the mono face at body size. A long line
 * wraps; its following rows have no numbers, and nothing scrolls sideways. [digits] is the width
 * of each number column for the whole file ([diffDigits]).
 */
@Composable
fun DiffLineRow(
    row: DiffRow,
    digits: Int,
    modifier: Modifier = Modifier,
) {
    val body = lineStyle(T.fontSizeBody, row.kind.ink, family = T.fontMono)
    val numbers =
        lineStyle(T.fontSizeCaption, row.kind.numberInk, family = T.fontMono)
            .copy(lineHeight = lineBox(body), textAlign = TextAlign.End)
    val column = numberWidth(digits, numbers)
    val fill = row.kind.fill
    Row(modifier.fillMaxWidth().then(if (fill != null) Modifier.background(fill) else Modifier)) {
        if (row.kind != DiffRowKind.Hunk) {
            for (number in listOf(row.old, row.new)) {
                Text(
                    number?.toString().orEmpty(),
                    Modifier
                        .padding(horizontal = T.spaceXs)
                        .width(column)
                        .clearAndSetSemantics {},
                    style = numbers,
                    maxLines = 1,
                )
            }
            Text(
                row.kind.sign,
                Modifier.width(signWidth(body)).clearAndSetSemantics {},
                style = body,
            )
        }
        Text(
            // An empty line keeps the height of one.
            row.text.ifEmpty { " " },
            Modifier.weight(1f).padding(start = T.spaceXs, end = T.spaceSm),
            style = body,
        )
    }
}

/** The width of [digits] digits in [style]. */
@Composable
private fun numberWidth(
    digits: Int,
    style: TextStyle,
): Dp {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(digits, style, density) {
        with(density) {
            measurer
                .measure("0".repeat(digits), style)
                .size.width
                .toDp()
        }
    }
}

/** The width of one mono character of [style]: the sign column. */
@Composable
private fun signWidth(style: TextStyle): Dp = numberWidth(1, style)

/** The line box of one row of [style], so a number sits on the first row of its line. */
@Composable
private fun lineBox(style: TextStyle) =
    with(LocalDensity.current) { (style.fontSize.toPx() * T.lineHeightUi.value).toSp() }
