package dev.tasty.android.settings

import androidx.annotation.StringRes
import io.github.tasty_terminal.tasty.R

/**
 * The words of a button, a menu item or a menu's description. [Default] is the default: an
 * action's name, `Custom N` for a menu, no description. [Given] is words the app gave and
 * [ActionName] an action's name, both shown in the screen's language. [Own] is what the user typed.
 */
sealed interface Words {
    data object Default : Words

    data class Given(
        val key: GivenWords,
    ) : Words

    data class ActionName(
        val action: AppAction,
    ) : Words

    data class Own(
        val text: String,
    ) : Words
}

/** The words the app gives in the first setup, by the name the settings file keeps them under. */
enum class GivenWords(
    val id: String,
    @param:StringRes val text: Int,
) {
    Workspace("group.workspace", R.string.keybind_group_workspace),
    Pane("group.pane", R.string.keybind_group_pane),
    Tab("group.tab", R.string.keybind_group_tab),
    Surface("group.surface", R.string.keybind_group_surface),
    ConfirmClose("confirm_close", R.string.qa_confirm_close),
    Confirm("confirm", R.string.qa_confirm),
    Cancel("cancel", R.string.qa_cancel),
    ;

    companion object {
        fun of(id: String): GivenWords? = entries.firstOrNull { it.id == id }
    }
}

/** A button's icon: one of the app's ([Tasty], by its name in the design canon) or an SVG the user added ([User], by its file). */
sealed interface IconRef {
    data class Tasty(
        val name: String,
    ) : IconRef

    data class User(
        val file: String,
    ) : IconRef
}

/** An SVG the user added: drawn in the theme's color as a mask, or, [colored], in the file's own colors. */
data class UserIcon(
    val file: String,
    val colored: Boolean,
)

/**
 * A button of the Easy controls bar, or an item of a menu. A button has an [icon]; an item has none.
 */
sealed interface QuickEntry {
    val name: Words
    val icon: IconRef?

    /** Runs [action]. */
    data class Run(
        val action: AppAction,
        override val name: Words = Words.Default,
        override val icon: IconRef? = null,
    ) : QuickEntry

    /**
     * Opens a menu of [items], with [note] above them. [number] is the N of its default name,
     * `Custom N`, given when it was made: the lowest no other menu had.
     */
    data class Menu(
        val number: Int,
        val items: List<QuickEntry> = emptyList(),
        override val name: Words = Words.Default,
        val note: Words = Words.Default,
        override val icon: IconRef? = null,
    ) : QuickEntry
}

/**
 * The Easy controls setting: its [buttons] from left to right, and the SVGs the user added that the
 * buttons and the floating keys use, by file. Whether the buttons show, and where, belongs to a
 * screen size ([SizeSetup]).
 *
 * A place in it is a path: the button's index, then an item's index in each menu down to it.
 */
data class EasyControls(
    val buttons: List<QuickEntry>,
    val icons: Map<String, UserIcon> = emptyMap(),
) {
    /** The entry at [path], or null when there is none. */
    fun at(path: List<Int>): QuickEntry? {
        var list = buttons
        var entry: QuickEntry? = null
        for ((depth, index) in path.withIndex()) {
            entry = list.getOrNull(index) ?: return null
            if (depth < path.lastIndex) list = (entry as? QuickEntry.Menu)?.items ?: return null
        }
        return entry
    }

    /** This setting with the entry at [path] replaced by [entry]. */
    fun replaced(
        path: List<Int>,
        entry: QuickEntry,
    ): EasyControls = copy(buttons = replaceIn(buttons, path, entry))

    /** This setting with the entry at [path] taken out. */
    fun removed(path: List<Int>): EasyControls =
        copy(buttons = editList(buttons, path.dropLast(1)) { it.removedAt(path.last()) })

    /** This setting with [entry] added last to the menu at [menu], or as the last button when [menu] is empty. */
    fun added(
        menu: List<Int>,
        entry: QuickEntry,
    ): EasyControls = copy(buttons = editList(buttons, menu) { it + entry })

    /** This setting with the entry at [path] moved [by] places in its list, when it can go there. */
    fun moved(
        path: List<Int>,
        by: Int,
    ): EasyControls =
        copy(
            buttons =
                editList(buttons, path.dropLast(1)) { list ->
                    val from = path.last()
                    val to = from + by
                    if (to !in list.indices) {
                        list
                    } else {
                        list.toMutableList().apply { add(to, removeAt(from)) }
                    }
                },
        )

    /** The lowest number no menu has, for a new menu's default name. */
    fun nextMenuNumber(): Int {
        val used = mutableSetOf<Int>()

        fun walk(list: List<QuickEntry>) {
            for (entry in list) {
                if (entry is QuickEntry.Menu) {
                    used += entry.number
                    walk(entry.items)
                }
            }
        }
        walk(buttons)
        return generateSequence(1) { it + 1 }.first { it !in used }
    }

    /** Whether some button, or an item of its menus, runs [action]. */
    fun runs(action: AppAction): Boolean {
        fun within(list: List<QuickEntry>): Boolean =
            list.any {
                when (it) {
                    is QuickEntry.Run -> it.action == action
                    is QuickEntry.Menu -> within(it.items)
                }
            }
        return within(buttons)
    }

    /** The user's SVGs some button, or an item of its menus, uses. */
    fun usedIcons(): Set<String> =
        buildSet {
            fun walk(list: List<QuickEntry>) {
                for (entry in list) {
                    (entry.icon as? IconRef.User)?.let { add(it.file) }
                    if (entry is QuickEntry.Menu) walk(entry.items)
                }
            }
            walk(buttons)
        }

    /** This setting without the SVGs that neither a button, an item of its menus nor [others] use. */
    fun swept(others: Set<String> = emptySet()): EasyControls {
        val used = usedIcons() + others
        return copy(icons = icons.filterKeys { it in used })
    }

    companion object {
        /** The most buttons the bar holds. */
        const val MAX_BUTTONS = 10

        /** The deepest a menu goes: a button's menu is level 1. */
        const val MAX_LEVEL = 5

        /** The first setup: one menu button that holds the actions of each object, closes behind a confirmation. */
        val FIRST: EasyControls
            get() {
                var number = 1

                fun menu(
                    name: Words,
                    items: List<QuickEntry>,
                    note: Words = Words.Default,
                ) = QuickEntry.Menu(++number, items, name, note)

                fun confirm(action: AppAction) =
                    menu(
                        Words.ActionName(action),
                        listOf(
                            QuickEntry.Run(action, Words.Given(GivenWords.Confirm)),
                            QuickEntry.Run(AppAction.CloseMenu, Words.Given(GivenWords.Cancel)),
                        ),
                        Words.Given(GivenWords.ConfirmClose),
                    )
                val run = { action: AppAction -> QuickEntry.Run(action) }
                val items =
                    listOf(
                        menu(
                            Words.Given(GivenWords.Workspace),
                            listOf(run(AppAction.NewWorkspace), confirm(AppAction.CloseWorkspace)),
                        ),
                        menu(
                            Words.Given(GivenWords.Pane),
                            listOf(
                                run(AppAction.SplitPaneRight),
                                run(AppAction.SplitPaneDown),
                                confirm(AppAction.ClosePane),
                            ),
                        ),
                        menu(Words.Given(GivenWords.Tab), listOf(run(AppAction.NewTab), confirm(AppAction.CloseTab))),
                        menu(
                            Words.Given(GivenWords.Surface),
                            listOf(
                                run(AppAction.SplitSurfaceRight),
                                run(AppAction.SplitSurfaceDown),
                                confirm(AppAction.CloseSurface),
                            ),
                        ),
                    )
                return EasyControls(
                    buttons = listOf(QuickEntry.Menu(1, items, icon = IconRef.Tasty("list"))),
                )
            }

        private fun replaceIn(
            list: List<QuickEntry>,
            path: List<Int>,
            entry: QuickEntry,
        ): List<QuickEntry> = editList(list, path.dropLast(1)) { it.replacedAt(path.last(), entry) }

        /** [list] with the list of the menu at [menu] (empty: [list] itself) changed by [change]. */
        private fun editList(
            list: List<QuickEntry>,
            menu: List<Int>,
            change: (List<QuickEntry>) -> List<QuickEntry>,
        ): List<QuickEntry> {
            if (menu.isEmpty()) return change(list)
            val head = list.getOrNull(menu.first()) as? QuickEntry.Menu ?: return list
            return list.replacedAt(menu.first(), head.copy(items = editList(head.items, menu.drop(1), change)))
        }

        private fun <T> List<T>.replacedAt(
            index: Int,
            value: T,
        ): List<T> = if (index in indices) toMutableList().apply { set(index, value) } else this

        private fun <T> List<T>.removedAt(index: Int): List<T> =
            if (index in
                indices
            ) {
                toMutableList().apply { removeAt(index) }
            } else {
                this
            }
    }
}

/** How many items [menu] holds, its menus' items included: what goes with it when it is removed. */
fun QuickEntry.Menu.allItems(): Int = items.sumOf { 1 + ((it as? QuickEntry.Menu)?.allItems() ?: 0) }
