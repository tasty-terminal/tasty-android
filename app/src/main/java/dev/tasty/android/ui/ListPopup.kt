package dev.tasty.android.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.tasty.android.ui.parts.LineText
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.flow.first
import dev.tasty.android.ui.TastyTokens as T

/** One item of a [ListPopup]. Every item is one row unit tall. */
sealed interface PopupItem {
    /** Starts a group: a rule is drawn on the item's top edge, inside it. */
    val rule: Boolean

    /** A group heading such as Workspaces. Not a target. */
    data class Heading(
        val label: String,
        override val rule: Boolean = false,
    ) : PopupItem

    /**
     * An action. A disabled row stays in place and is not tappable, so rows do not move between
     * openings. [current] marks the one row already in effect, such as the workspace on screen.
     *
     * [lead] stands before the label at its own width, such as the small picture of a layout.
     * [icon] leads the label, drawn with whether the row is enabled; [indent] keeps its room empty
     * so the label lines up with rows that have one. [chevron] says the row opens another menu in
     * the popup's place: such a row [stays], so choosing it does not close the popup. [thin] draws
     * a short rule inset at both sides on the top edge, between rows of one source. [quiet] draws
     * the label in secondary ink, for a row that only closes the menu. [value] is a word at the
     * row's end, such as the bar a widget is on now. [onLongClick] is what a long press does, in the
     * popup's place.
     */
    data class Action(
        val label: String,
        val enabled: Boolean = true,
        val current: Boolean = false,
        override val rule: Boolean = false,
        val lead: (@Composable () -> Unit)? = null,
        val icon: (@Composable (enabled: Boolean) -> Unit)? = null,
        val indent: Boolean = false,
        val chevron: Boolean = false,
        val stays: Boolean = chevron,
        val thin: Boolean = false,
        val quiet: Boolean = false,
        val value: String? = null,
        val onLongClick: (() -> Unit)? = null,
        val onClick: () -> Unit,
    ) : PopupItem
}

/**
 * Where a list that drops down from a button of the tab bar hangs: its top edge is [top] under the
 * area's, and its right edge [end] from the area's.
 */
class PopupDrop(
    val top: Dp,
    val end: Dp,
)

/** The back row of a menu opened from a row of another: the back glyph and [label], the opening row's name. */
class PopupBack(
    val label: String,
    val onClick: () -> Unit,
)

/**
 * The Android list popup: a list in the middle of the window over a scrim. Every Android menu uses
 * it, whether opened by a long press or by a button. It fills the area it is placed in, which ends
 * above an open on-screen keyboard, so the keyboard stays where it is.
 *
 * The list is a whole number of rows tall and scrolling rests on row edges, so a row is never shown
 * in part. While rows are out of view a scroll lane stands at the right. Tapping the scrim or going
 * back closes the popup without a choice; choosing a row runs it and closes the popup. [onBack],
 * when given, is what going back does instead. [sub] is a second line under the title, for words
 * that stay in view while the rows scroll.
 *
 * A menu the user made has no [title]: it starts with [back], the row that goes one menu back,
 * when it was opened from a row of another, then with its description, [note], when it has one.
 * Both stay in view while the rows scroll, as a title does.
 *
 * [foot] is one row under the list that stays in view too. The list opens with the row [shown] in
 * view, or without it with the first row that can be picked. With [drop] it hangs from a button
 * instead of standing in the middle; [label] names a list without a title to accessibility.
 *
 * In a short area the description, the margin and the title give way so that one row fits
 * ([fitRows]). Where not even the border, one row and [foot] fit, the on-screen keyboard closes.
 */
@Composable
fun ListPopup(
    title: String?,
    items: List<PopupItem>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onBack: () -> Unit = onDismiss,
    sub: String? = null,
    back: PopupBack? = null,
    note: String? = null,
    foot: PopupItem.Action? = null,
    shown: Int? = null,
    drop: PopupDrop? = null,
    label: String? = null,
) {
    val noteStyle = LocalTextStyle.current.merge(menuNoteStyle)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val lengths = { width: Int ->
        with(density) {
            val inner = width - (T.borderWidth.roundToPx() + T.androidPopupPaddingX.roundToPx()) * 2
            PopupLengths(
                row = T.androidPopupRowHeight.roundToPx(),
                border = T.borderWidth.roundToPx(),
                margin = T.androidPopupMargin.roundToPx(),
                title = if (title != null || back != null) T.androidPopupTitleHeight.roundToPx() else 0,
                note = if (note != null) measurer.noteHeight(note, noteStyle, inner) + T.spaceMd.roundToPx() * 2 else 0,
                foot = if (foot != null) T.androidPopupRowHeight.roundToPx() else 0,
            )
        }
    }
    PopupShell(
        onDismiss,
        modifier,
        onBack,
        drop = drop,
        label = label,
        fit = { width, free -> fitRows(free, items.size, lengths(width)) },
    ) { free, width, fit ->
        if (drop == null) KeyboardGivesWay(free < lengths(width).least)
        if (title != null && fit.title) PopupTitle(title, sub)
        if (back != null && fit.title) PopupBackRow(back)
        if (note != null && fit.note) MenuNote(note, noteStyle)
        // A list that changes in place, as a menu opened from a row does, starts again at its top.
        key(items.size, back?.label) { PopupList(items, fit.rows, free, shown ?: firstPick(items), onDismiss) }
        if (foot != null) PopupRow(foot, onDismiss)
    }
}

/** The height of the words of a description in [width] pixels. */
private fun TextMeasurer.noteHeight(
    note: String,
    style: TextStyle,
    width: Int,
): Int =
    measure(
        note,
        style,
        TextOverflow.Ellipsis,
        maxLines = NOTE_LINES,
        constraints = Constraints(maxWidth = maxOf(0, width)),
    ).size.height

/**
 * Closes the on-screen keyboard while the popup over it is [tight], too short for one row. It is
 * asked once the keyboard has come to rest, as the area changes while it moves. It is not opened again.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KeyboardGivesWay(tight: Boolean) {
    val density = LocalDensity.current
    val height = WindowInsets.ime.getBottom(density)
    val rests = height > 0 && height == WindowInsets.imeAnimationTarget.getBottom(density)
    val window = LocalActivity.current?.window
    val view = LocalView.current
    LaunchedEffect(tight && rests) {
        if (tight && rests && window != null) {
            WindowCompat.getInsetsController(window, view).hide(WindowInsetsCompat.Type.ime())
        }
    }
}

@Composable
private fun PopupBackRow(back: PopupBack) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val label = stringResource(R.string.page_back)
    Row(
        Modifier
            .fillMaxWidth()
            .height(T.androidPopupTitleHeight)
            .background(if (pressed) T.overlayActive else T.bgPanel)
            .bottomRule(T.menuSeparator)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = back.onClick)
            .semantics { contentDescription = label }
            .padding(end = T.androidPopupPaddingX),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(T.androidPopupRowHeight), contentAlignment = Alignment.Center) {
            Icon(
                TastyIcons.chevronLeft,
                contentDescription = null,
                tint = T.iconButtonFg,
                modifier = Modifier.size(T.iconSizeMd),
            )
        }
        LineText(back.label, T.androidPopupFontSize, T.textPrimary, weight = T.fontWeightSemibold)
    }
}

/** The description of a menu the user made, above its rows: three lines at most, cut at the end of the third. */
@Composable
private fun MenuNote(
    text: String,
    style: TextStyle,
) {
    Box(
        Modifier
            .fillMaxWidth()
            .bottomRule(T.menuSeparator)
            .padding(horizontal = T.androidPopupPaddingX, vertical = T.spaceMd),
    ) {
        Text(text, style = style, maxLines = NOTE_LINES, overflow = TextOverflow.Ellipsis)
    }
}

private val menuNoteStyle = TextStyle(T.textPrimary, T.fontSizeBody, lineHeight = T.lineHeightUi)

/** The most lines a menu's description shows in the popup. */
private const val NOTE_LINES = 3

/**
 * The frame every Android popup shares: a scrim over the area it is placed in, and in its middle a
 * panel with a title row. [content] goes under the title and gets the height the panel may take.
 * Tapping the scrim calls [onDismiss], and so does going back unless [onBack] is given. The panel is
 * up to [width] wide. With [drop] it hangs from a button instead of standing in the middle.
 */
@Composable
internal fun PopupFrame(
    title: String?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onBack: () -> Unit = onDismiss,
    sub: String? = null,
    width: Dp = T.androidPopupMaxWidth,
    drop: PopupDrop? = null,
    label: String? = null,
    content: @Composable ColumnScope.(room: Dp) -> Unit,
) {
    val density = LocalDensity.current
    val margin = with(density) { T.androidPopupMargin.roundToPx() }
    PopupShell(
        onDismiss,
        modifier,
        onBack,
        width,
        drop,
        label,
        fit = { _, _ -> PopupFit(margin, 1) },
    ) { free, _, _ ->
        if (title != null) PopupTitle(title, sub)
        content(with(density) { (free - margin * 2).toDp() })
    }
}

/**
 * The scrim and the panel of [PopupFrame], without a title row. [fit] gives how the popup stands in
 * its area from the width of the panel and the free height, in pixels, and [content] gets the free
 * height, that width and the fit. A popup with [drop] keeps the margin under it.
 */
@Composable
internal fun PopupShell(
    onDismiss: () -> Unit,
    modifier: Modifier,
    onBack: () -> Unit,
    width: Dp = T.androidPopupMaxWidth,
    drop: PopupDrop? = null,
    label: String? = null,
    fit: (width: Int, free: Int) -> PopupFit,
    content: @Composable ColumnScope.(free: Int, width: Int, fit: PopupFit) -> Unit,
) {
    BackHandler(onBack = onBack)
    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .background(T.scrimBg)
            .clickable(interactionSource = null, indication = null, onClick = onDismiss)
            .padding(
                start = T.androidPopupMargin,
                top = drop?.top ?: 0.dp,
                end = drop?.end ?: T.androidPopupMargin,
            ),
        contentAlignment = if (drop == null) Alignment.Center else Alignment.TopEnd,
    ) {
        val panel = min(maxWidth, width)
        val margin = T.androidPopupMargin
        // Under a button the place is given, and only the margin at the bottom is the popup's own.
        val (inner, free) =
            with(LocalDensity.current) {
                panel.roundToPx() to constraints.maxHeight + if (drop == null) 0 else margin.roundToPx()
            }
        val stands = fit(inner, free)
        val over = with(LocalDensity.current) { stands.margin.toDp() }
        Column(
            Modifier
                .padding(top = if (drop == null) over else 0.dp, bottom = if (drop == null) over else margin)
                .width(panel)
                .then(if (label != null) Modifier.semantics { paneTitle = label } else Modifier)
                .shadow(if (drop == null) 16.dp else 6.dp, RoundedCornerShape(T.radius))
                .background(T.bgPanel, RoundedCornerShape(T.radius))
                .border(T.borderWidth, T.borderFrame, RoundedCornerShape(T.radius))
                .padding(T.borderWidth)
                // Taps inside the popup must not reach the scrim.
                .clickable(interactionSource = null, indication = null, onClick = {}),
        ) {
            content(free, inner, stands)
        }
    }
}

@Composable
internal fun PopupTitle(
    title: String,
    sub: String?,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .height(T.androidPopupTitleHeight)
            .bottomRule(T.menuSeparator)
            .padding(horizontal = T.androidPopupPaddingX),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = title,
            color = T.textPrimary,
            fontSize = T.androidPopupFontSize,
            fontWeight = T.fontWeightSemibold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (sub != null) LineText(sub, T.fontSizeCaption, T.textSecondary)
    }
}

/** The rows of a popup, [rows] of them in view, in an area [free] pixels high. */
@Composable
private fun PopupList(
    items: List<PopupItem>,
    rows: Int,
    free: Int,
    shown: Int,
    onDismiss: () -> Unit,
) {
    val state = rememberLazyListState(initialFirstVisibleItemIndex = openAt(shown, rows))
    // Another height of the area leaves the list where it is, unless nothing that can be picked is in
    // view then. The area counts, not the rows: as many can fit while the title gives way.
    var fitted by rememberSaveable { mutableIntStateOf(free) }
    LaunchedEffect(free, rows) {
        if (free == fitted) return@LaunchedEffect
        // A list under the finger comes to rest on a row first.
        snapshotFlow { state.isScrollInProgress }.first { !it }
        fitted = free
        if (!picksInView(items, state.firstVisibleItemIndex, rows)) state.scrollToItem(openAt(shown, rows))
    }
    val fling = rememberSnapFlingBehavior(state, SnapPosition.Start)
    val scrolls = items.size > rows
    Row(Modifier.fillMaxWidth().height(T.androidPopupRowHeight * rows)) {
        LazyColumn(
            state = state,
            flingBehavior = fling,
            modifier = Modifier.weight(1f).fillMaxHeight(),
        ) {
            items(items.size) { index ->
                when (val item = items[index]) {
                    is PopupItem.Heading -> PopupHeading(item)
                    is PopupItem.Action -> PopupRow(item, onDismiss)
                }
            }
        }
        if (scrolls) {
            val above by remember { derivedStateOf { state.canScrollBackward } }
            val below by remember { derivedStateOf { state.canScrollForward } }
            val at by remember {
                derivedStateOf {
                    val max = (items.size - rows).coerceAtLeast(1)
                    (state.firstVisibleItemIndex.toFloat() / max).coerceIn(0f, 1f)
                }
            }
            ScrollLane(above, below, share = rows.toFloat() / items.size, at = at)
        }
    }
}

@Composable
private fun PopupHeading(item: PopupItem.Heading) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(T.androidPopupRowHeight)
            .topRule(item.rule)
            .padding(start = T.androidPopupPaddingX, end = T.androidPopupPaddingX, bottom = T.spaceSm),
        contentAlignment = Alignment.BottomStart,
    ) {
        Text(
            text = item.label,
            color = T.textSecondary,
            fontSize = T.fontSizeCaption,
            fontWeight = T.fontWeightSemibold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PopupRow(
    item: PopupItem.Action,
    onDismiss: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val wide = item.lead != null || item.icon != null || item.indent
    Row(
        Modifier
            .fillMaxWidth()
            .height(T.androidPopupRowHeight)
            .background(if (pressed && item.enabled) T.overlayActive else T.bgPanel)
            // After the background, so the rule draws over it.
            .topRule(item.rule)
            // The row in effect says so to accessibility; its check mark is only drawn. Rows of a
            // popup of actions are not choices, so the others say nothing of it.
            .then(if (item.current) Modifier.semantics { selected = true } else Modifier)
            .then(if (item.thin && !item.rule) Modifier.thinRule() else Modifier)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                enabled = item.enabled,
                role = Role.Button,
                onLongClick = item.onLongClick,
            ) {
                if (!item.stays) onDismiss()
                item.onClick()
            }.padding(horizontal = T.androidPopupPaddingX),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (wide) T.spaceMd else T.spaceSm),
    ) {
        item.lead?.invoke()
        val icon = item.icon
        if (icon != null) {
            Box(Modifier.size(T.iconSizeMd), contentAlignment = Alignment.Center) { icon(item.enabled) }
        } else if (item.indent) {
            Box(Modifier.size(T.iconSizeMd))
        }
        Text(
            text = item.label,
            color =
                when {
                    !item.enabled -> T.textDisabled
                    item.quiet -> T.textSecondary
                    else -> T.textPrimary
                },
            fontSize = T.androidPopupFontSize,
            fontWeight = if (item.current) T.fontWeightSemibold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (item.value != null) {
            Text(
                text = item.value,
                color = if (item.enabled) T.textSecondary else T.textMuted,
                fontSize = T.fontSizeBody,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = (T.androidPopupMaxWidth - T.androidPopupPaddingX * 2) / 2),
            )
        }
        if (item.current) {
            Icon(
                TastyIcons.check,
                contentDescription = null,
                tint = T.accentPrimary,
                modifier = Modifier.size(T.iconSizeMd),
            )
        }
        if (item.chevron) {
            Icon(
                TastyIcons.chevronRight,
                contentDescription = null,
                tint = if (item.enabled) T.textSecondary else T.textDisabled,
                modifier = Modifier.size(T.iconSizeMd),
            )
        }
    }
}

/**
 * The lane at the right of a list that scrolls. A chevron at each end is lit when rows lie that way
 * and dimmed at that end; the thumb shows the share in view and the place. Not a target.
 */
@Composable
internal fun ScrollLane(
    above: Boolean,
    below: Boolean,
    share: Float,
    at: Float,
) {
    Column(Modifier.width(T.androidPopupLaneWidth).fillMaxHeight().background(T.surfaceRaised)) {
        LaneEnd(TastyIcons.chevronUp, lit = above)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            val thumb: Dp = maxHeight * share
            Box(
                Modifier
                    .offset(y = (maxHeight - thumb) * at)
                    .width(T.androidPopupThumbWidth)
                    .height(thumb)
                    .background(T.textMuted, RoundedCornerShape(T.radiusSm)),
            )
        }
        LaneEnd(TastyIcons.chevronDown, lit = below)
    }
}

/** One end of a scroll lane: its chevron, lit when rows lie that way. */
@Composable
internal fun LaneEnd(
    icon: ImageVector,
    lit: Boolean,
) {
    Box(Modifier.fillMaxWidth().height(T.androidPopupLaneWidth), contentAlignment = Alignment.Center) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (lit) T.textSecondary else T.textDisabled,
            modifier = Modifier.size(T.androidPopupLaneGlyph),
        )
    }
}

private fun Modifier.topRule(show: Boolean): Modifier =
    if (!show) {
        this
    } else {
        drawBehind {
            val y = T.borderWidth.toPx() / 2
            drawLine(T.menuSeparator, Offset(0f, y), Offset(size.width, y), T.borderWidth.toPx())
        }
    }

/** A rule on the top edge, inset by the row inset at both sides, in the lighter separator ink. */
private fun Modifier.thinRule(): Modifier =
    drawBehind {
        val y = T.borderWidth.toPx() / 2
        val inset = T.androidPopupPaddingX.toPx()
        drawLine(T.separator, Offset(inset, y), Offset(size.width - inset, y), T.borderWidth.toPx())
    }

private fun Modifier.bottomRule(color: androidx.compose.ui.graphics.Color): Modifier =
    drawBehind {
        val y = size.height - T.borderWidth.toPx() / 2
        drawLine(color, Offset(0f, y), Offset(size.width, y), T.borderWidth.toPx())
    }
