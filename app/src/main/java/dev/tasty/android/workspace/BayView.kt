package dev.tasty.android.workspace

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.tasty.android.core.WorkspaceSummary
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.BayWidth
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.QuickEntry
import dev.tasty.android.ui.LaneEnd
import dev.tasty.android.ui.PopupItem
import dev.tasty.android.ui.ScrollLane
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.label
import dev.tasty.android.ui.parts.lineStyle
import io.github.tasty_terminal.tasty.R
import dev.tasty.android.ui.TastyTokens as T

/** What on a bay, or the button that opens one, keeps its pressed ground while the menu it opened is open. */
internal sealed interface BayHeld {
    data class Workspace(
        val id: Long,
    ) : BayHeld

    data object Open : BayHeld

    /** The button in the tab bar that lists the workspaces. */
    data object List : BayHeld
}

/** How a bay draws its cells: a square of the top or bottom bar, a square of a narrow sidebar, or a row with a name. */
private enum class CellKind {
    Across,
    Narrow,
    Named,
    ;

    val square: Boolean get() = this != Named
}

/**
 * The bay of [edge], with its line toward the workspace: the widgets in order, and Collapse as its
 * last cell, always in view. A sidebar is drawn [width] wide and fills the height it is given; the
 * top and bottom bars fill the width. Nothing on it takes the focus from the terminal.
 */
@Composable
internal fun BayView(
    edge: Edge,
    context: WorkspaceContext,
    width: BayWidth = BayWidth.Narrow,
) {
    val shown = context.setup.easy && context.easy.buttons.isNotEmpty()
    val widgets =
        context.setup
            .bay(edge)
            .widgets
            .filter { it != BayWidget.Buttons || shown }
    if (edge.side) SideBay(edge, width, widgets, context) else AcrossBay(edge, widgets, context)
}

@Composable
private fun SideBay(
    edge: Edge,
    width: BayWidth,
    widgets: List<BayWidget>,
    context: WorkspaceContext,
) {
    val narrow = width == BayWidth.Narrow
    val kind = if (narrow) CellKind.Narrow else CellKind.Named
    val workspaces = context.snapshot.workspaces
    Row(Modifier.fillMaxHeight()) {
        if (edge == Edge.Right) SideLine()
        BoxWithConstraints(Modifier.width(width.dp.dp).fillMaxHeight().background(T.bgSidebar)) {
            val height = maxHeight
            val share = BayShare.of(height, widgets, workspaces.size, context.easy.buttons.size, narrow)
            Column(Modifier.fillMaxSize()) {
                Column(Modifier.weight(1f).fillMaxWidth()) {
                    if (share.whole) {
                        WholeRun(height, widgets, kind, context)
                    } else {
                        widgets.forEachIndexed { index, widget ->
                            if (index > 0) WidgetLine(across = false)
                            when (widget) {
                                BayWidget.Logo -> LogoCell(kind, context)
                                BayWidget.Workspaces -> WorkspaceList(share.rows, kind, context, Modifier.weight(1f))
                                BayWidget.Buttons -> ButtonCells(share.slots, kind, context)
                            }
                        }
                    }
                }
                WidgetLine(across = false)
                CollapseCell(edge, kind, context)
            }
        }
        if (edge == Edge.Left) SideLine()
    }
}

@Composable
private fun AcrossBay(
    edge: Edge,
    widgets: List<BayWidget>,
    context: WorkspaceContext,
) {
    val line = @Composable { Box(Modifier.fillMaxWidth().height(T.borderWidth).background(T.separator)) }
    Column(Modifier.fillMaxWidth().background(T.bgSidebar)) {
        if (edge == Edge.Bottom) line()
        BoxWithConstraints(Modifier.fillMaxWidth().height(T.androidBayHeight)) {
            val slots = acrossSlots(maxWidth, widgets)
            Row(Modifier.fillMaxSize()) {
                Row(Modifier.weight(1f)) {
                    widgets.forEachIndexed { index, widget ->
                        if (index > 0) WidgetLine(across = true)
                        when (widget) {
                            BayWidget.Logo -> {
                                LogoCell(CellKind.Across, context)
                            }

                            BayWidget.Buttons -> {
                                ButtonCells(slots, CellKind.Across, context)
                            }

                            // Only a sidebar holds them.
                            BayWidget.Workspaces -> {}
                        }
                    }
                }
                WidgetLine(across = true)
                CollapseCell(edge, CellKind.Across, context)
            }
        }
        if (edge == Edge.Top) line()
    }
}

/** A sidebar's line toward the workspace, over the sidebar's own ground. */
@Composable
private fun SideLine() {
    Box(
        Modifier
            .width(T.borderWidth)
            .fillMaxHeight()
            .background(T.bgSidebar)
            .background(T.separator),
    )
}

/** The line between two widgets: across a sidebar, or down the row of a top or bottom bar, short of both its edges. */
@Composable
private fun WidgetLine(across: Boolean) {
    if (across) {
        Box(
            Modifier
                .padding(vertical = T.spaceSm)
                .width(T.borderWidth)
                .fillMaxHeight()
                .background(T.separator),
        )
    } else {
        Box(Modifier.fillMaxWidth().height(T.borderWidth).background(T.separator))
    }
}

/** One cell of a bay, read aloud as [label]: [glyph], and in a named row [text] beside it and [end] after it. */
@Composable
private fun BayCell(
    kind: CellKind,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    held: Boolean = false,
    ink: Color = T.textPrimary,
    text: String = label,
    end: (@Composable (ink: Color) -> Unit)? = null,
    glyph: @Composable (ink: Color) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val glyphInk = if (enabled) T.iconButtonFg else T.textDisabled
    val textInk = if (enabled) ink else T.textDisabled
    val size =
        if (kind == CellKind.Across) {
            Modifier.size(T.androidBayHeight)
        } else {
            Modifier.fillMaxWidth().height(T.androidPopupRowHeight)
        }
    Row(
        size
            .background(if ((pressed || held) && enabled) T.overlayActive else Color.Transparent)
            .focusProperties { canFocus = false }
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ).semantics { contentDescription = label }
            .padding(horizontal = if (kind.square) 0.dp else T.spaceMd),
        horizontalArrangement =
            if (kind.square) Arrangement.Center else Arrangement.spacedBy(T.spaceMd),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (kind.square) {
            glyph(glyphInk)
            end?.invoke(glyphInk)
        } else {
            Box(Modifier.widthIn(min = T.androidTabLogoSize), contentAlignment = Alignment.Center) { glyph(glyphInk) }
            CellText(text, textInk, Modifier.weight(1f))
            end?.invoke(textInk)
        }
    }
}

@Composable
private fun CellText(
    text: String,
    ink: Color,
    modifier: Modifier = Modifier,
    weight: FontWeight = FontWeight.Normal,
) {
    Text(
        text,
        modifier = modifier,
        style = lineStyle(T.androidPopupFontSize, ink, weight),
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun CellIcon(
    icon: ImageVector,
    ink: Color,
) {
    Icon(icon, contentDescription = null, tint = ink, modifier = Modifier.size(T.iconSizeMd))
}

@Composable
private fun LogoCell(
    kind: CellKind,
    context: WorkspaceContext,
) {
    val title = stringResource(R.string.app_name)
    BayCell(kind, title, onClick = { context.openPopup(tastyMenu(context, title)) }) {
        Image(painterResource(R.drawable.tasty_logo), null, Modifier.size(T.androidTabLogoSize))
    }
}

@Composable
private fun CollapseCell(
    edge: Edge,
    kind: CellKind,
    context: WorkspaceContext,
) {
    val icon =
        when (edge) {
            Edge.Left -> TastyIcons.chevronsLeft
            Edge.Right -> TastyIcons.chevronsRight
            Edge.Top -> TastyIcons.chevronsUp
            Edge.Bottom -> TastyIcons.chevronsDown
        }
    BayCell(kind, stringResource(R.string.bay_collapse), { context.toggleBay(edge) }, ink = T.textSecondary) {
        CellIcon(icon, it)
    }
}

/** The button of the Easy controls at [index]. */
@Composable
private fun ButtonCell(
    index: Int,
    kind: CellKind,
    context: WorkspaceContext,
) {
    val entry = context.easy.buttons.getOrNull(index) ?: return
    BayCell(
        kind,
        entry.label(),
        onClick = { context.press(index) },
        enabled = context.canPress(entry),
        held = context.openQuick == QuickStart.Button(index),
        end =
            if (entry is QuickEntry.Menu) {
                { ink -> Icon(TastyIcons.chevronDown, null, tint = ink, modifier = Modifier.size(T.iconSizeXs)) }
            } else {
                null
            },
    ) { EntryGlyph(entry, context.easy, it) }
}

/** The Easy controls buttons in [slots] cells, by the tab bar's rule when not all fit: `…`, then the last ones. */
@Composable
private fun ButtonCells(
    slots: Int,
    kind: CellKind,
    context: WorkspaceContext,
) {
    val arrangement = QuickArrangement.of(context.easy.buttons.size, slots)
    if (arrangement.more.isNotEmpty()) {
        BayCell(
            kind,
            stringResource(R.string.qa_more),
            onClick = { context.openPopup(Popup.Quick(QuickStart.More(arrangement.more))) },
            held = context.openQuick is QuickStart.More,
        ) { CellIcon(TastyIcons.more, it) }
    }
    for (index in arrangement.shown) ButtonCell(index, kind, context)
}

@Composable
private fun NewWorkspaceCell(
    kind: CellKind,
    context: WorkspaceContext,
) {
    BayCell(
        kind,
        context.labels.newWorkspace,
        context.model::newWorkspace,
        ink = T.textSecondary,
        text = stringResource(R.string.bay_new),
    ) { CellIcon(TastyIcons.plus, it) }
}

/** A workspace: its name, or its letters in a narrow sidebar. A long press opens its menu and does not switch to it. */
@Composable
private fun WorkspaceRow(
    workspace: WorkspaceSummary,
    kind: CellKind,
    context: WorkspaceContext,
) {
    val id = workspace.id.toLong()
    val current = workspace.id == context.snapshot.activeWorkspace
    val interaction = remember { MutableInteractionSource() }
    val touched by interaction.collectIsPressedAsState()
    val pressed = touched || context.bayHeld == BayHeld.Workspace(id)
    val rename = stringResource(R.string.bay_rename_workspace)
    val save = stringResource(R.string.btn_save)
    val ink =
        when {
            !current -> T.textPrimary
            pressed -> T.textOnActiveHover
            else -> T.textOnActive
        }
    Box(
        Modifier
            .fillMaxWidth()
            .height(T.androidPopupRowHeight)
            .background(if (current) T.surfaceActive else Color.Transparent)
            .background(if (pressed) T.overlayActive else Color.Transparent)
            .drawBehind {
                if (current) {
                    drawRect(T.accentPrimaryOnActive, size = Size(T.selectionEdgeWidth.toPx(), size.height))
                }
            }.focusProperties { canFocus = false }
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Tab,
                onLongClick = { context.openPopup(workspaceMenu(context, workspace, rename, save)) },
                onClick = { context.model.selectWorkspace(id) },
            ).semantics { contentDescription = workspace.name }
            .padding(horizontal = if (kind.square) 0.dp else T.spaceMd),
        contentAlignment = if (kind.square) Alignment.Center else Alignment.CenterStart,
    ) {
        CellText(
            if (kind.square) initials(workspace.name) else workspace.name,
            ink,
            weight = if (current) T.fontWeightSemibold else FontWeight.Normal,
        )
    }
}

/** The menu a long press on a workspace opens, under its whole name. [held] is what it was pressed on. */
internal fun workspaceMenu(
    context: WorkspaceContext,
    workspace: WorkspaceSummary,
    rename: String,
    save: String,
    held: BayHeld = BayHeld.Workspace(workspace.id.toLong()),
): Popup {
    val id = workspace.id.toLong()
    val input =
        Popup.Input(
            title = rename,
            initial = workspace.name,
            placeholder = workspace.name,
            confirmLabel = save,
        ) { context.model.renameWorkspace(id, it) }
    return Popup.Menu(
        title = workspace.name,
        items =
            listOf(
                PopupItem.Action(rename) { context.openPopup(input) },
                PopupItem.Action(context.labels.closeWorkspace, rule = true) { context.model.closeWorkspace(id) },
            ),
        held = held,
    )
}

/** The workspaces in [rows] rows, then New workspace, which stays while the rows scroll. */
@Composable
private fun WorkspaceList(
    rows: Int,
    kind: CellKind,
    context: WorkspaceContext,
    modifier: Modifier,
) {
    val workspaces = context.snapshot.workspaces
    val current = workspaces.indexOfFirst { it.id == context.snapshot.activeWorkspace }
    Column(modifier.fillMaxWidth()) {
        BayRows(workspaces.size, rows, kind, current, context.snapshot.activeWorkspace) {
            WorkspaceRow(workspaces[it], kind, context)
        }
        NewWorkspaceCell(kind, context)
    }
}

/**
 * Everything over Collapse as one run of cells that scrolls, in a sidebar [height] tall: too short for one row of the
 * list beside the other widgets. The buttons in it need no `…`.
 */
@Composable
private fun WholeRun(
    height: Dp,
    widgets: List<BayWidget>,
    kind: CellKind,
    context: WorkspaceContext,
) {
    val workspaces = context.snapshot.workspaces
    val current = workspaces.indexOfFirst { it.id == context.snapshot.activeWorkspace }
    val cells = mutableListOf<@Composable () -> Unit>()
    var shown = 0
    for (widget in widgets) {
        when (widget) {
            BayWidget.Logo -> {
                cells += { LogoCell(kind, context) }
            }

            BayWidget.Workspaces -> {
                shown = cells.size + current
                for (workspace in workspaces) cells += { WorkspaceRow(workspace, kind, context) }
                cells += { NewWorkspaceCell(kind, context) }
            }

            BayWidget.Buttons -> {
                for (index in context.easy.buttons.indices) cells += { ButtonCell(index, kind, context) }
            }
        }
    }
    val room = wholeIn(height - T.androidPopupRowHeight - T.borderWidth, T.androidPopupRowHeight)
    val lane = if (kind == CellKind.Narrow && cells.size > room) 1 else 0
    val rows = minOf(maxOf(1, room - lane), cells.size)
    BayRows(cells.size, rows, kind, shown, context.snapshot.activeWorkspace) { cells[it]() }
}

/**
 * [count] rows of which [rows] are in view. When there are more they scroll, resting on row edges:
 * beside a lane, or in a narrow sidebar between the lane's two ends. The row at [shown] is scrolled
 * into view when [key] changes.
 */
@Composable
private fun BayRows(
    count: Int,
    rows: Int,
    kind: CellKind,
    shown: Int,
    key: Any,
    row: @Composable (Int) -> Unit,
) {
    if (count <= rows) {
        for (index in 0 until count) row(index)
        return
    }
    val state = rememberLazyListState()
    LaunchedEffect(key, rows, count) {
        val first = state.firstVisibleItemIndex
        when {
            shown < 0 -> {}

            shown < first -> {
                state.scrollToItem(shown)
            }

            shown >= first + rows -> {
                state.scrollToItem(shown - rows + 1)
            }
        }
    }
    val above by remember { derivedStateOf { state.canScrollBackward } }
    val below by remember { derivedStateOf { state.canScrollForward } }
    val list = @Composable { modifier: Modifier ->
        LazyColumn(
            state = state,
            flingBehavior = rememberSnapFlingBehavior(state, SnapPosition.Start),
            modifier = modifier.height(T.androidPopupRowHeight * rows),
        ) { items(count) { row(it) } }
    }
    if (kind == CellKind.Narrow) {
        Box(Modifier.background(T.surfaceRaised)) { LaneEnd(TastyIcons.chevronUp, lit = above) }
        list(Modifier.fillMaxWidth())
        Box(Modifier.background(T.surfaceRaised)) { LaneEnd(TastyIcons.chevronDown, lit = below) }
    } else {
        val at by remember(count, rows) {
            derivedStateOf { (state.firstVisibleItemIndex.toFloat() / (count - rows)).coerceIn(0f, 1f) }
        }
        Row(Modifier.fillMaxWidth().height(T.androidPopupRowHeight * rows)) {
            list(Modifier.weight(1f))
            ScrollLane(above, below, share = rows.toFloat() / count, at = at)
        }
    }
}
