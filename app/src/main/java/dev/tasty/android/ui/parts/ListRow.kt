package dev.tasty.android.ui.parts

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.controlClick
import dev.tasty.android.ui.rightClickAsLongPress
import dev.tasty.android.ui.TastyTokens as T

/** One line of text that never wraps. [kind] picks its face and the end it is cut at. */
@Composable
internal fun LineText(
    text: String,
    size: TextUnit,
    color: Color,
    modifier: Modifier = Modifier,
    kind: LineKind = LineKind.Plain,
    weight: FontWeight = FontWeight.Normal,
) {
    Text(
        text = text,
        modifier = modifier,
        style = lineStyle(size, color, weight, if (kind == LineKind.Plain) T.fontUi else T.fontMono),
        maxLines = 1,
        softWrap = false,
        overflow = if (kind == LineKind.Path) TextOverflow.StartEllipsis else TextOverflow.Ellipsis,
    )
}

/** A path on one line in the mono face, cut at its start so its last part stays in view. */
@Composable
fun PathText(
    text: String,
    size: TextUnit,
    color: Color,
    modifier: Modifier = Modifier,
) {
    LineText(text, size, color, modifier, LineKind.Path)
}

/**
 * The list row of a page: one row unit tall, with a name line and an optional detail line under
 * it, both inside the unit.
 *
 * [lead] is a [RowCheck] before the text and [icon] a leading glyph. [checked] makes the row one
 * that picks: a [RowCheck] leads it and it reads as a check box that [onClick] turns. [nameEnd] is
 * a mark on the name line, after the name, for a row whose detail line needs the whole width.
 * [end] holds marks or a [RowValue]: a value takes at most half the row. [chevron] says the row
 * opens another page; [button] is one [RowButton] that reaches the row's end edge.
 *
 * With [endWide] the two lines keep their own width and a value takes the rest of the row, for a row
 * whose name is a short word of the app and whose value can be long. A long note about such a row
 * goes under it ([RowNote]).
 *
 * The row's width goes first to the lead, the glyph, the chevron and the button, each whole, then
 * to [end], then to the name: the name gives way first, and a mark is narrowed (cut at its end)
 * only when the name has no width left, so a button is never narrowed below one row unit.
 *
 * A row that is not [enabled] stays in place and is not a target; its [reason] takes the detail
 * line. [detailTone] replaces the detail ink, for a result such as a connection that failed.
 * [rule] starts a group that has no heading, and [selected] marks the one row in effect. [held]
 * keeps the pressed ground while something the row opened, such as its list, is open. Without
 * [onClick] the row is read only.
 */
@Composable
fun ListRow(
    name: String,
    modifier: Modifier = Modifier,
    lead: (@Composable () -> Unit)? = null,
    icon: ImageVector? = null,
    nameKind: LineKind = LineKind.Plain,
    nameEnd: (@Composable () -> Unit)? = null,
    detail: String? = null,
    detailKind: LineKind = LineKind.Plain,
    detailTone: Color? = null,
    end: (@Composable RowScope.() -> Unit)? = null,
    endWide: Boolean = false,
    chevron: Boolean = false,
    button: (@Composable () -> Unit)? = null,
    checked: Boolean? = null,
    enabled: Boolean = true,
    reason: String? = null,
    rule: Boolean = false,
    selected: Boolean = false,
    held: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val isPressed by interaction.collectIsPressedAsState()
    val pressed = (isPressed || held) && enabled && onClick != null
    val sub = if (!enabled && reason != null) reason else detail
    val subInk =
        when {
            !enabled -> T.textMuted
            detailTone != null -> detailTone
            pressed -> T.textMutedRaised
            else -> T.textMuted
        }
    val glyphInk = if (enabled) T.textSecondary else T.textDisabled
    val endInset = if (button == null) T.androidPopupPaddingX else 0.dp
    val target =
        if (onClick == null) {
            Modifier
        } else if (checked != null) {
            Modifier.rightClickAsLongPress().toggleable(
                value = checked,
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = { onClick() },
            )
        } else {
            Modifier.controlClick(
                interactionSource = interaction,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
        }
    CompositionLocalProvider(LocalRowPressed provides pressed) {
        BoxWithConstraints(
            modifier
                .fillMaxWidth()
                .height(T.androidPopupRowHeight)
                .background(if (pressed) T.overlayActive else Color.Transparent)
                .then(if (rule) Modifier.topRule(T.menuSeparator) else Modifier)
                .then(target),
        ) {
            // A value at the end takes half the row at most, and marks beside an end button share that half with the
            // button, which keeps its whole unit: the name keeps the other half. Marks without a button keep their whole
            // words.
            val valueMost = (maxWidth - T.androidPopupPaddingX * 2) / 2
            val endLimit = if (endWide) Dp.Unspecified else valueMost
            val leading = lead ?: checked?.let { on -> { RowCheck(on, enabled = enabled) } }
            Layout(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(T.androidPopupRowHeight)
                        .padding(start = T.androidPopupPaddingX, end = endInset),
                content = {
                    if (leading != null) Box(Modifier.layoutId(RowSlot.Lead)) { leading() }
                    if (icon != null) {
                        Icon(
                            icon,
                            contentDescription = null,
                            tint = glyphInk,
                            modifier = Modifier.layoutId(RowSlot.Icon).size(T.iconSizeMd),
                        )
                    }
                    Column(Modifier.layoutId(RowSlot.Text)) {
                        val nameInk = if (enabled) T.textPrimary else T.textDisabled
                        val nameWeight = if (selected) T.fontWeightSemibold else FontWeight.Normal
                        if (nameEnd == null) {
                            LineText(name, T.androidPopupFontSize, nameInk, kind = nameKind, weight = nameWeight)
                        } else {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(T.spaceSm),
                            ) {
                                LineText(
                                    name,
                                    T.androidPopupFontSize,
                                    nameInk,
                                    Modifier.weight(1f, fill = false),
                                    nameKind,
                                    nameWeight,
                                )
                                nameEnd()
                            }
                        }
                        if (sub != null) {
                            LineText(sub, T.fontSizeCaption, subInk, kind = if (enabled) detailKind else LineKind.Plain)
                        }
                    }
                    if (end != null) {
                        CompositionLocalProvider(LocalRowValueMost provides endLimit) {
                            Row(
                                Modifier.layoutId(RowSlot.End),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(T.spaceXs, Alignment.End),
                                content = end,
                            )
                        }
                    }
                    if (chevron) {
                        Icon(
                            TastyIcons.chevronRight,
                            contentDescription = null,
                            tint = glyphInk,
                            modifier = Modifier.layoutId(RowSlot.Chevron).size(T.iconSizeMd),
                        )
                    }
                    if (button != null) Box(Modifier.layoutId(RowSlot.Button)) { button() }
                },
            ) { measurables, constraints ->
                val gap = T.spaceMd.roundToPx()
                val bySlot = measurables.associateBy { checkNotNull(it.layoutId) as RowSlot }
                val loose = constraints.copy(minWidth = 0, minHeight = 0)
                // The fixed slots first, each whole: a button keeps its unit even when nothing else fits.
                val fixed =
                    listOf(RowSlot.Lead, RowSlot.Icon, RowSlot.Chevron, RowSlot.Button)
                        .mapNotNull { slot -> bySlot[slot]?.let { slot to it.measure(loose) } }
                        .toMap()
                val gaps = gap * (bySlot.size - 1).coerceAtLeast(0)
                val left = (constraints.maxWidth - gaps - fixed.values.sumOf { it.width }).coerceAtLeast(0)
                val buttonPlaced = fixed[RowSlot.Button]
                val endMost =
                    if (buttonPlaced != null) {
                        (valueMost.roundToPx() - buttonPlaced.width - gap).coerceIn(0, left)
                    } else {
                        left
                    }
                val textSlot = bySlot.getValue(RowSlot.Text)
                val textOwn = if (endWide) textSlot.maxIntrinsicWidth(constraints.maxHeight).coerceAtMost(left) else 0
                val endPlaced =
                    bySlot[RowSlot.End]?.measure(loose.copy(maxWidth = (left - textOwn).coerceAtMost(endMost)))
                val textWidth = (left - (endPlaced?.width ?: 0)).coerceAtLeast(0)
                val text = textSlot.measure(loose.copy(minWidth = textWidth, maxWidth = textWidth))
                val placed =
                    RowSlot.entries.mapNotNull { slot ->
                        when (slot) {
                            RowSlot.Text -> text
                            RowSlot.End -> endPlaced
                            RowSlot.Lead, RowSlot.Icon, RowSlot.Chevron, RowSlot.Button -> fixed[slot]
                        }
                    }
                layout(constraints.maxWidth, constraints.maxHeight) {
                    var x = 0
                    for (item in placed) {
                        item.placeRelative(x, (constraints.maxHeight - item.height) / 2)
                        x += item.width + gap
                    }
                }
            }
        }
    }
}

/** The places of a list row, in the order they stand. */
private enum class RowSlot { Lead, Icon, Text, End, Chevron, Button }

/** The most width a [RowValue] at the end of a list row may take: half the row between its insets. */
internal val LocalRowValueMost = compositionLocalOf { Dp.Unspecified }

/**
 * A value at the end of a row, such as the shell in effect: one line in secondary ink, cut at its
 * end when it is longer than half the row. [mono] draws a value that is not a word.
 */
@Composable
fun RowValue(
    text: String,
    modifier: Modifier = Modifier,
    mono: Boolean = false,
) {
    val most = LocalRowValueMost.current
    Text(
        text = text,
        modifier = if (most.isSpecified) modifier.widthIn(max = most) else modifier,
        color = if (LocalRowPressed.current) T.textSecondaryRaised else T.textSecondary,
        fontSize = T.fontSizeBody,
        fontFamily = if (mono) T.fontMono else T.fontUi,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * An icon button at the end of a row, one row unit square. [label] is its content description. A
 * button whose action is not available stays in place. [held] keeps its pressed ground while what
 * it opened is open.
 */
@Composable
fun RowButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    held: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        modifier
            .size(T.androidPopupRowHeight)
            .background(if ((pressed || held) && enabled) T.overlayActive else Color.Transparent)
            .controlClick(
                interactionSource = interaction,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (enabled) T.iconButtonFg else T.textDisabled,
            modifier = Modifier.size(T.iconSizeMd),
        )
    }
}

/**
 * The check box that leads a row which picks items. It is drawn only; the row is the target. Off,
 * it is an empty box whose edge alone says it is a control; on, it is filled with a check.
 */
@Composable
fun RowCheck(
    on: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val shape = RoundedCornerShape(T.radiusSm)
    val edge =
        when {
            !enabled -> T.textDisabled
            on -> T.accentPrimary
            else -> T.borderControl
        }
    Box(
        modifier
            .size(T.iconSizeMd)
            .background(if (on && enabled) T.accentPrimary else Color.Transparent, shape)
            .border(T.borderWidth, edge, shape),
        contentAlignment = Alignment.Center,
    ) {
        if (on && enabled) {
            Icon(
                TastyIcons.check,
                contentDescription = null,
                tint = T.textOnAccent,
                modifier = Modifier.size(T.iconSizeXs),
            )
        }
    }
}

/**
 * A group heading on a page: one row unit, its label at the bottom. [rule] draws a rule above it,
 * for every group but the first.
 */
@Composable
fun GroupHeading(
    label: String,
    modifier: Modifier = Modifier,
    rule: Boolean = false,
) {
    Box(
        modifier
            .fillMaxWidth()
            .height(T.androidPopupRowHeight)
            .then(if (rule) Modifier.topRule(T.menuSeparator) else Modifier)
            .padding(start = T.androidPopupPaddingX, end = T.androidPopupPaddingX, bottom = T.spaceSm),
        contentAlignment = Alignment.BottomStart,
    ) {
        Text(
            text = label,
            color = T.textSecondary,
            fontSize = T.fontSizeCaption,
            fontWeight = T.fontWeightSemibold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
