package dev.tasty.android.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.tasty.android.core.SplitOrientation
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.IconRef
import dev.tasty.android.settings.QuickEntry
import dev.tasty.android.settings.ShownLayout
import dev.tasty.android.ui.ListPopup
import dev.tasty.android.ui.PopupBack
import dev.tasty.android.ui.PopupDrop
import dev.tasty.android.ui.PopupItem
import dev.tasty.android.ui.QuickIcon
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.defaultIcon
import dev.tasty.android.ui.label
import dev.tasty.android.ui.noteText
import dev.tasty.android.workspace.QuickArrangement.Companion.LIST
import io.github.tasty_terminal.tasty.R
import kotlin.math.floor
import dev.tasty.android.ui.TastyTokens as T

/**
 * How many buttons of the Easy controls bar fit whole in 40% of the width of the pane at the top
 * right, [paneWidth]: at least one, `…` or a single button, beside the logo.
 */
fun quickSlots(paneWidth: Dp): Int =
    maxOf(1, floor(paneWidth.value * BAR_SHARE / T.androidTabButtonWidth.value).toInt())

/**
 * What the bar shows: the buttons under `…` (empty when all fit) and the buttons in the bar, by index.
 * The button that lists the workspaces is [LIST].
 */
data class QuickArrangement(
    val more: List<Int>,
    val shown: List<Int>,
) {
    /** The slots the bar takes: `…`, when there is one, and the buttons shown. */
    val slots: Int get() = shown.size + if (more.isEmpty()) 0 else 1

    companion object {
        /**
         * [count] buttons in [slots] slots. When they do not all fit, the last `slots − 1` keep their
         * places next to the logo and the first slot is `…`, which holds the rest. With [list] the
         * button that lists the workspaces follows them and takes a slot as they do.
         */
        fun of(
            count: Int,
            slots: Int,
            list: Boolean = false,
        ): QuickArrangement {
            val all = (0 until count) + if (list) listOf(LIST) else emptyList()
            if (all.size <= slots) return QuickArrangement(emptyList(), all)
            val under = all.size - (slots - 1)
            return QuickArrangement(all.take(under), all.drop(under))
        }

        /** Stands for the button that lists the workspaces, which is not one of the user's. */
        const val LIST = -1
    }
}

/** Where a button's menu starts: the menu of the button at [index], or the merged menu of the buttons under `…`. */
internal sealed interface QuickStart {
    data class Button(
        val index: Int,
    ) : QuickStart

    data class More(
        val indices: List<Int>,
    ) : QuickStart
}

/** Whether [action] can run now. */
internal fun WorkspaceContext.canRun(action: AppAction): Boolean {
    val pane = snapshot.focusedPane()
    val tab = pane?.tabs?.firstOrNull { it.id == pane.activeTab }
    return when (action) {
        AppAction.NewWorkspace, AppAction.CloseWorkspace -> true

        AppAction.ToggleFloatingKeys, AppAction.CloseMenu -> true

        AppAction.ToggleLeftBay, AppAction.ToggleRightBay, AppAction.ToggleTopBay, AppAction.ToggleBottomBay,
        -> action.edge?.let { setup.bay(it).on } == true

        AppAction.SplitPaneRight, AppAction.SplitPaneDown, AppAction.ClosePane, AppAction.NewTab -> pane != null

        AppAction.CloseTab, AppAction.RenameTab -> tab != null

        AppAction.SplitSurfaceRight, AppAction.SplitSurfaceDown, AppAction.CloseSurface -> tab != null
    }
}

/** Runs [action] on what has the focus: the workspace on screen, the focused pane, its tab, its surface. */
internal fun WorkspaceContext.run(action: AppAction) {
    if (!canRun(action)) return
    val pane = snapshot.focusedPane()
    val tab = pane?.tabs?.firstOrNull { it.id == pane.activeTab }
    val paneId = pane?.id?.toLong()
    val surface = tab?.focusedSurface?.toLong()
    when (action) {
        AppAction.NewWorkspace -> {
            model.newWorkspace()
        }

        AppAction.CloseWorkspace -> {
            model.closeWorkspace(snapshot.activeWorkspace.toLong())
        }

        AppAction.SplitPaneRight -> {
            paneId?.let { model.splitPane(it, SplitOrientation.SIDE_BY_SIDE) }
        }

        AppAction.SplitPaneDown -> {
            paneId?.let { model.splitPane(it, SplitOrientation.STACKED) }
        }

        AppAction.ClosePane -> {
            paneId?.let(model::closePane)
        }

        AppAction.NewTab -> {
            paneId?.let(model::newTab)
        }

        AppAction.CloseTab -> {
            tab?.let { model.closeTab(it.id.toLong()) }
        }

        AppAction.RenameTab -> {
            tab?.let { openPopup(renamePopup(this, it)) }
        }

        AppAction.SplitSurfaceRight -> {
            surface?.let { model.splitSurface(it, SplitOrientation.SIDE_BY_SIDE) }
        }

        AppAction.SplitSurfaceDown -> {
            surface?.let { model.splitSurface(it, SplitOrientation.STACKED) }
        }

        AppAction.CloseSurface -> {
            surface?.let(model::closeSurface)
        }

        AppAction.ToggleFloatingKeys -> {
            togglePad()
        }

        AppAction.ToggleLeftBay, AppAction.ToggleRightBay, AppAction.ToggleTopBay, AppAction.ToggleBottomBay -> {
            action.edge?.let(toggleBay)
        }

        AppAction.CloseMenu -> {}
    }
}

/** Whether the button [entry] can be pressed now: a menu always opens. */
internal fun WorkspaceContext.canPress(entry: QuickEntry): Boolean =
    (entry as? QuickEntry.Run)?.let { canRun(it.action) } ?: true

/** Presses the Easy controls button at [index]: runs its action or opens its menu, or the list of workspaces. */
internal fun WorkspaceContext.press(index: Int) {
    if (index == LIST) return openPopup(Popup.Quick(QuickStart.Button(LIST)))
    when (val entry = easy.buttons.getOrNull(index)) {
        is QuickEntry.Run -> {
            run(entry.action)
        }

        is QuickEntry.Menu -> {
            openPopup(Popup.Quick(QuickStart.Button(index)))
        }

        null -> {}
    }
}

/** The icon of the button [entry] of [easy], in [ink]. */
@Composable
internal fun EntryGlyph(
    entry: QuickEntry,
    easy: EasyControls,
    ink: Color,
) {
    QuickIcon(
        entry.icon,
        defaultIcon(entry),
        ink,
        enabled = ink != T.textDisabled,
        user = easy.icons[(entry.icon as? IconRef.User)?.file],
    )
}

/**
 * The Easy controls buttons of the pane at the top right, ending at [endX]: the logo, or the pane's edge. Each is a
 * tab bar button, its target reaching below the bar; a rule parts them from the tabs and +. The
 * button that lists the workspaces is the last of them.
 */
@Composable
internal fun QuickBar(
    easy: EasyControls,
    arrangement: QuickArrangement,
    endX: Dp,
    context: WorkspaceContext,
) {
    if (arrangement.slots == 0) return
    val start = endX - T.androidTabButtonWidth * arrangement.slots
    Box(
        Modifier
            .offset(x = start)
            .width(T.borderWidth)
            .height(T.androidTabHeight)
            .background(T.tabSeparator),
    )
    val held = context.openQuick
    var x = start
    if (arrangement.more.isNotEmpty()) {
        QuickButton(
            x = x,
            label = stringResource(R.string.qa_more),
            menu = false,
            enabled = true,
            held = held is QuickStart.More || (held == QuickStart.Button(LIST) && LIST in arrangement.more),
            onClick = { context.openPopup(Popup.Quick(QuickStart.More(arrangement.more))) },
        ) { ink -> Icon(TastyIcons.more, null, tint = ink, modifier = Modifier.size(T.iconSizeMd)) }
        x += T.androidTabButtonWidth
    }
    for (index in arrangement.shown) {
        if (index == LIST) {
            QuickButton(
                x = x,
                label = stringResource(R.string.workspace_list),
                menu = true,
                enabled = true,
                held = held == QuickStart.Button(LIST),
                onClick = { context.press(LIST) },
            ) { ink -> Icon(TastyIcons.layers, null, tint = ink, modifier = Modifier.size(T.iconSizeMd)) }
            x += T.androidTabButtonWidth
            continue
        }
        val entry = easy.buttons[index]
        QuickButton(
            x = x,
            label = entry.label(),
            menu = entry is QuickEntry.Menu,
            enabled = context.canPress(entry),
            held = held == QuickStart.Button(index),
            onClick = { context.press(index) },
        ) { ink -> EntryGlyph(entry, easy, ink) }
        x += T.androidTabButtonWidth
    }
}

@Composable
private fun QuickButton(
    x: Dp,
    label: String,
    menu: Boolean,
    enabled: Boolean,
    held: Boolean,
    onClick: () -> Unit,
    glyph: @Composable (ink: Color) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val ink = if (enabled) T.iconButtonFg else T.textDisabled
    Box(
        Modifier
            .offset(x = x)
            .width(T.androidTabButtonWidth)
            .height(T.androidTabHeight + T.androidTabButtonReach)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClickLabel = label,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.TopCenter,
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(T.androidTabHeight)
                .background(if ((pressed || held) && enabled) T.overlayActive else Color.Transparent),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            glyph(ink)
            if (menu) Icon(TastyIcons.chevronDown, null, tint = ink, modifier = Modifier.size(T.iconSizeXs))
        }
    }
}

/**
 * The popup of a button's menu, or of `…`. A row that opens a menu shows it in the same popup,
 * under a back row; the back row and the system back go one menu back, and a tap outside closes
 * every level. A row that runs an action runs it and closes the popup. The list of workspaces drops
 * down from its own button, and opens as a menu does from its row under `…`.
 */
@Composable
internal fun QuickMenuPopup(
    easy: EasyControls,
    start: QuickStart,
    context: WorkspaceContext,
    onDismiss: () -> Unit,
) {
    // The menus opened from rows, each by its path and the name of the row that opened it.
    var opened by remember(start) { mutableStateOf(emptyList<Pair<List<Int>, String>>()) }
    val top = opened.lastOrNull()
    val goBack = { opened = opened.dropLast(1) }
    val push = { path: List<Int>, label: String -> opened = opened + (path to label) }
    if (start == QuickStart.Button(LIST)) {
        WorkspacesDrop(context, onDismiss)
        return
    }
    if (top?.first == listOf(LIST)) {
        WorkspacesPopup(context, onDismiss, back = PopupBack(top.second, goBack))
        return
    }
    val emptyRow = stringResource(R.string.qa_menu_empty)
    val items: List<PopupItem>
    val note: String?
    if (top == null && start is QuickStart.More) {
        items = moreRows(easy, start.indices, context, push, emptyRow)
        note = null
    } else {
        val path = top?.first ?: listOf((start as QuickStart.Button).index)
        val menu = easy.at(path) as? QuickEntry.Menu
        if (menu == null) {
            onDismiss()
            return
        }
        items = menuRows(menu, path, context, push, emptyRow)
        note = menu.noteText()
    }
    ListPopup(
        title = null,
        items = items,
        onDismiss = onDismiss,
        onBack = if (top != null) goBack else onDismiss,
        back = top?.let { PopupBack(it.second, goBack) },
        note = note,
    )
}

/** The list of workspaces hanging from its button: under the tab bar, at the end of the room between the bays. */
@Composable
private fun WorkspacesDrop(
    context: WorkspaceContext,
    onDismiss: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val shown = context.shown
        val over = if (shown.standing(Edge.Top)) T.androidBayHeight + T.borderWidth else 0.dp
        val side = shown.drawnWidths(maxWidth.value)[Edge.Right]?.let { (it.dp + ShownLayout.LINE).dp } ?: 0.dp
        val drop =
            PopupDrop(
                top = over + T.androidTabHeight + T.borderWidth + T.spaceXs,
                end = side + T.androidPopupMargin,
            )
        WorkspacesPopup(context, onDismiss, drop = drop)
    }
}

/**
 * The workspaces, the one on screen marked and in view, with New workspace under them. A long press
 * on one opens its menu in the list's place.
 */
@Composable
private fun WorkspacesPopup(
    context: WorkspaceContext,
    onDismiss: () -> Unit,
    back: PopupBack? = null,
    drop: PopupDrop? = null,
) {
    val rename = stringResource(R.string.bay_rename_workspace)
    val save = stringResource(R.string.btn_save)
    val workspaces = context.snapshot.workspaces
    val active = context.snapshot.activeWorkspace
    ListPopup(
        title = null,
        items =
            workspaces.map { workspace ->
                PopupItem.Action(
                    workspace.name,
                    current = workspace.id == active,
                    onLongClick = {
                        context.openPopup(workspaceMenu(context, workspace, rename, save, BayHeld.List))
                    },
                ) { context.model.selectWorkspace(workspace.id.toLong()) }
            },
        onDismiss = onDismiss,
        onBack = back?.onClick ?: onDismiss,
        back = back,
        foot =
            PopupItem.Action(
                context.labels.newWorkspace,
                rule = true,
                icon = { Icon(TastyIcons.plus, null, tint = T.textSecondary, modifier = Modifier.size(T.iconSizeMd)) },
            ) { context.model.newWorkspace() },
        shown = workspaces.indexOfFirst { it.id == active },
        drop = drop,
        label = stringResource(R.string.workspace_list),
    )
}

@Composable
private fun menuRows(
    menu: QuickEntry.Menu,
    path: List<Int>,
    context: WorkspaceContext,
    push: (List<Int>, String) -> Unit,
    emptyRow: String,
): List<PopupItem> {
    if (menu.items.isEmpty()) return listOf(PopupItem.Action(emptyRow, enabled = false) {})
    return menu.items.mapIndexed { index, item -> itemRow(item, path + index, context, push) }
}

@Composable
private fun itemRow(
    item: QuickEntry,
    path: List<Int>,
    context: WorkspaceContext,
    push: (List<Int>, String) -> Unit,
    rule: Boolean = false,
    thin: Boolean = false,
    indent: Boolean = false,
): PopupItem.Action {
    val label = item.label()
    return when (item) {
        is QuickEntry.Run -> {
            PopupItem.Action(
                label,
                enabled = context.canRun(item.action),
                rule = rule,
                thin = thin,
                indent = indent,
                quiet = item.action == AppAction.CloseMenu,
            ) { context.run(item.action) }
        }

        is QuickEntry.Menu -> {
            PopupItem.Action(label, rule = rule, thin = thin, indent = indent, chevron = true) { push(path, label) }
        }
    }
}

/**
 * The rows of `…`: for each button under it, left to right, a run button's one row with its icon,
 * or a menu button's rows. A rule across the width parts the rows of two buttons, a thin rule the
 * rows of one menu. When any row has an icon, the others keep its room so the labels line up. The
 * list of workspaces is one row that opens it.
 */
@Composable
private fun moreRows(
    easy: EasyControls,
    indices: List<Int>,
    context: WorkspaceContext,
    push: (List<Int>, String) -> Unit,
    emptyRow: String,
): List<PopupItem> {
    val icons = indices.any { it == LIST || easy.buttons.getOrNull(it) is QuickEntry.Run }
    val rows = mutableListOf<PopupItem>()
    val workspaces = stringResource(R.string.workspace_list)
    for ((order, index) in indices.withIndex()) {
        if (index == LIST) {
            rows +=
                PopupItem.Action(
                    workspaces,
                    rule = order > 0,
                    icon = {
                        Icon(
                            TastyIcons.layers,
                            null,
                            tint = T.textSecondary,
                            modifier = Modifier.size(T.iconSizeMd),
                        )
                    },
                    chevron = true,
                ) { push(listOf(LIST), workspaces) }
            continue
        }
        val button = easy.buttons.getOrNull(index) ?: continue
        val rule = order > 0
        when (button) {
            is QuickEntry.Run -> {
                val enabled = context.canRun(button.action)
                val user = easy.icons[(button.icon as? IconRef.User)?.file]
                rows +=
                    PopupItem.Action(
                        button.label(),
                        enabled = enabled,
                        rule = rule,
                        icon = { on ->
                            QuickIcon(
                                button.icon,
                                defaultIcon(button),
                                if (on) T.textSecondary else T.textDisabled,
                                on,
                                user = user,
                            )
                        },
                        quiet = button.action == AppAction.CloseMenu,
                    ) { context.run(button.action) }
            }

            is QuickEntry.Menu -> {
                if (button.items.isEmpty()) {
                    rows += PopupItem.Action(emptyRow, enabled = false, rule = rule, indent = icons) {}
                }
                button.items.forEachIndexed { itemIndex, item ->
                    rows +=
                        itemRow(
                            item,
                            listOf(index, itemIndex),
                            context,
                            push,
                            rule && itemIndex == 0,
                            itemIndex > 0,
                            icons,
                        )
                }
            }
        }
    }
    return rows
}

/** The share of the top right pane's width the bar may take. */
private const val BAR_SHARE = 0.4f
