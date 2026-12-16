package dev.tasty.android.ui.parts

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Constraints
import dev.tasty.android.ui.TastyIcons
import io.github.tasty_terminal.tasty.R
import dev.tasty.android.ui.TastyTokens as T

/** How a text sent by others folds. Rows are counted as shown, after wrapping. */
internal object RemoteTextFold {
    /** Rows shown while folded. */
    const val ROWS = 8

    /** Rows shown while folded in a band over a document, which is to stay in view. */
    const val ROWS_OVER_DOCUMENT = 2

    /** Whether a text of [rows] rows, [fold] of them shown while folded, gets the row that opens and closes it. */
    fun tall(
        rows: Int,
        fold: Int = ROWS,
    ): Boolean = rows > fold
}

/**
 * Text that others sent or wrote, shown as it came: what the remote sent, lines read from a config
 * file, the reason text of a failure. [label] says where it came from, so it is never read as the
 * app's own words. The text is in the mono face on its own ground and wraps; nothing scrolls
 * sideways.
 *
 * Its length has no bound. The block shows its first [fold] rows and folds the rest behind a row that
 * opens the whole text in place; the page scrolls, the block does not. Rows are counted after
 * wrapping, so one long line folds too, and folding stops on a row edge. The text can be selected
 * and copied with the system's long press. Nothing here keeps it: it lives as long as the caller
 * holds it.
 */
@Composable
fun RemoteText(
    label: String,
    text: String,
    modifier: Modifier = Modifier,
    fold: Int = RemoteTextFold.ROWS,
) {
    var open by remember(text) { mutableStateOf(false) }
    var rows by remember(text) { mutableIntStateOf(0) }
    // The bottom edge of the last row shown while folded, in pixels; 0 until the text is laid out.
    var foldEdge by remember(text) { mutableIntStateOf(0) }
    val tall = RemoteTextFold.tall(rows, fold)
    val folded = tall && !open
    val shape = RoundedCornerShape(T.radius)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(T.spaceXs)) {
        Text(text = label, style = lineStyle(T.fontSizeCaption, T.textSecondary, T.fontWeightSemibold))
        Box(
            Modifier
                .fillMaxWidth()
                .background(T.bgSidebar, shape)
                .border(T.borderWidth, T.borderDefault, shape)
                .padding(T.borderWidth + T.spaceSm),
        ) {
            SelectionContainer {
                Text(
                    text = text,
                    style = lineStyle(T.fontSizeCaption, T.textSecondary, family = T.fontMono),
                    onTextLayout = { layout ->
                        val tallNow = RemoteTextFold.tall(layout.lineCount, fold)
                        rows = layout.lineCount
                        foldEdge = if (tallNow) layout.getLineBottom(fold - 1).toInt() else 0
                    },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clipToBounds()
                            .layout { measurable, constraints ->
                                // The whole text is laid out; a folded block shows its first rows only.
                                val placeable = measurable.measure(constraints.copy(maxHeight = Constraints.Infinity))
                                val height = if (folded && foldEdge > 0) foldEdge else placeable.height
                                layout(placeable.width, height) { placeable.place(0, 0) }
                            },
                )
            }
        }
        if (tall) {
            FoldRow(open, rows) { open = !open }
        }
    }
}

/** The row under a tall text: it opens the whole text, or folds it again. */
@Composable
private fun FoldRow(
    open: Boolean,
    rows: Int,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = RoundedCornerShape(T.radius)
    Row(
        Modifier
            .fillMaxWidth()
            .height(T.androidPopupRowHeight)
            .background(if (pressed) T.overlayActive else Color.Transparent, shape)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(T.spaceSm),
    ) {
        Icon(
            if (open) TastyIcons.chevronUp else TastyIcons.chevronDown,
            contentDescription = null,
            tint = T.textPrimary,
            modifier = Modifier.size(T.iconSizeMd),
        )
        Text(
            text =
                if (open) {
                    stringResource(R.string.text_show_less)
                } else {
                    pluralStringResource(R.plurals.text_show_all, rows, rows)
                },
            color = T.textPrimary,
            fontSize = T.fontSizeBody,
            fontWeight = T.fontWeightSemibold,
        )
    }
}
