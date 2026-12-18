package dev.tasty.android.settings

import androidx.annotation.StringRes
import io.github.tasty_terminal.tasty.R

/**
 * The groups the app's actions are listed in, in the desktop's order. [FloatingKeys] and [Menu] hold what
 * only a button or a menu runs.
 */
enum class ActionGroup(
    @param:StringRes val label: Int,
) {
    Workspace(R.string.keybind_group_workspace),
    Pane(R.string.keybind_group_pane),
    Tab(R.string.keybind_group_tab),
    Surface(R.string.keybind_group_surface),
    FloatingKeys(R.string.pad_name),
    Menu(R.string.qa_menu_group),
}

/**
 * An action of the app that a key or an Easy controls button runs. [id] is the name the settings
 * file keeps it under; [label] is the app's own words for it. A [bindable] action has keys;
 * showing the floating keys and Close menu run only from a button or a menu and have none.
 */
enum class AppAction(
    val id: String,
    val group: ActionGroup,
    @param:StringRes val label: Int,
    val bindable: Boolean = true,
) {
    NewWorkspace("workspace.new", ActionGroup.Workspace, R.string.workspace_new),
    CloseWorkspace("workspace.close", ActionGroup.Workspace, R.string.workspace_close),
    SplitPaneRight("pane.split_right", ActionGroup.Pane, R.string.pane_split_right),
    SplitPaneDown("pane.split_down", ActionGroup.Pane, R.string.pane_split_down),
    ClosePane("pane.close", ActionGroup.Pane, R.string.pane_close),
    NewTab("tab.new", ActionGroup.Tab, R.string.tab_new),
    CloseTab("tab.close", ActionGroup.Tab, R.string.tab_close),
    RenameTab("tab.rename", ActionGroup.Tab, R.string.tab_rename),
    SplitSurfaceRight("surface.split_right", ActionGroup.Surface, R.string.surface_split_right),
    SplitSurfaceDown("surface.split_down", ActionGroup.Surface, R.string.surface_split_down),
    CloseSurface("surface.close", ActionGroup.Surface, R.string.surface_close),
    ToggleFloatingKeys("floating_keys.toggle", ActionGroup.FloatingKeys, R.string.pad_toggle, bindable = false),
    CloseMenu("menu.close", ActionGroup.Menu, R.string.qa_action_close_menu, bindable = false),
    ;

    companion object {
        /** The actions that take keys, in the order the pages list them. */
        val BINDABLE: List<AppAction> = entries.filter { it.bindable }

        /** The action kept under [id], or null for a name this app does not know. */
        fun of(id: String): AppAction? = entries.firstOrNull { it.id == id }
    }
}
