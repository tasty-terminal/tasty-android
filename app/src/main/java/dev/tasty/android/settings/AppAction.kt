package dev.tasty.android.settings

import androidx.annotation.StringRes
import io.github.tasty_terminal.tasty.R

/**
 * The groups the app's actions are listed in, in the desktop's order, with the bays last. [FloatingKeys] and
 * [Menu] hold what only a button or a menu runs.
 */
enum class ActionGroup(
    @param:StringRes val label: Int,
) {
    Workspace(R.string.keybind_group_workspace),
    Pane(R.string.keybind_group_pane),
    Tab(R.string.keybind_group_tab),
    Surface(R.string.keybind_group_surface),
    Bays(R.string.size_bars_heading),
    FloatingKeys(R.string.pad_name),
    Menu(R.string.qa_menu_group),
}

/**
 * An action of the app that a key or an Easy controls button runs. [id] is the name the settings
 * file keeps it under: the desktop Tasty's name for the same action. The desktop has no action for
 * showing the floating keys (`toggle_key_remote`) or Close menu (`close_menu`); those two are named
 * by the same rule, lowercase words joined by underscores.
 * [label] is the app's own words for it. A [bindable] action has keys;
 * showing the floating keys and Close menu run only from a button or a menu and have none.
 * [edge] is the edge whose bay the action puts away or opens; null for any other action.
 */
enum class AppAction(
    val id: String,
    val group: ActionGroup,
    @param:StringRes val label: Int,
    val bindable: Boolean = true,
    val edge: Edge? = null,
) {
    NewWorkspace("new_workspace", ActionGroup.Workspace, R.string.workspace_new),
    CloseWorkspace("close_workspace", ActionGroup.Workspace, R.string.workspace_close),
    SplitPaneRight("split_pane_vertical", ActionGroup.Pane, R.string.pane_split_right),
    SplitPaneDown("split_pane_horizontal", ActionGroup.Pane, R.string.pane_split_down),
    ClosePane("close_pane", ActionGroup.Pane, R.string.pane_close),
    NewTab("new_tab", ActionGroup.Tab, R.string.tab_new),
    CloseTab("close_active", ActionGroup.Tab, R.string.tab_close),
    RenameTab("rename_tab", ActionGroup.Tab, R.string.tab_rename),
    SplitSurfaceRight("split_surface_vertical", ActionGroup.Surface, R.string.surface_split_right),
    SplitSurfaceDown("split_surface_horizontal", ActionGroup.Surface, R.string.surface_split_down),
    CloseSurface("close_surface", ActionGroup.Surface, R.string.surface_close),
    ToggleLeftBay("toggle_left_sidebar", ActionGroup.Bays, R.string.bay_toggle_left, edge = Edge.Left),
    ToggleRightBay("toggle_right_sidebar", ActionGroup.Bays, R.string.bay_toggle_right, edge = Edge.Right),
    ToggleTopBay("toggle_top_bar", ActionGroup.Bays, R.string.bay_toggle_top, edge = Edge.Top),
    ToggleBottomBay("toggle_bottom_bar", ActionGroup.Bays, R.string.bay_toggle_bottom, edge = Edge.Bottom),
    ToggleFloatingKeys("toggle_key_remote", ActionGroup.FloatingKeys, R.string.pad_toggle, bindable = false),
    CloseMenu("close_menu", ActionGroup.Menu, R.string.qa_action_close_menu, bindable = false),
    ;

    /** Whether it changes the layout on screen, and so every screen size with that layout. */
    val changesLayout: Boolean get() = this == ToggleFloatingKeys

    companion object {
        /** The actions that take keys, in the order the pages list them. */
        val BINDABLE: List<AppAction> = entries.filter { it.bindable }

        /** The action kept under [id], or null for a name this app does not know. */
        fun of(id: String): AppAction? = entries.firstOrNull { it.id == id }
    }
}
