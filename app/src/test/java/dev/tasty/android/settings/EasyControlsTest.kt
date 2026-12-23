package dev.tasty.android.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Easy controls buttons, their menus, and the edits the Buttons pages make. */
class EasyControlsTest {
    private val first = EasyControls.FIRST

    @Test
    fun theFirstSetupIsOneMenuOfTheFourObjects() {
        val button = first.buttons.single() as QuickEntry.Menu
        assertEquals(1, button.number)
        assertEquals(IconRef.Tasty("list"), button.icon)
        assertEquals(
            listOf(GivenWords.Workspace, GivenWords.Pane, GivenWords.Tab, GivenWords.Surface),
            button.items.map { ((it as QuickEntry.Menu).name as Words.Given).key },
        )
    }

    @Test
    fun anActionIsFoundInAnyMenu() {
        assertTrue(first.runs(AppAction.CloseSurface))
        assertEquals(false, first.runs(AppAction.ToggleFloatingKeys))
        val deep = first.added(listOf(0, 0, 1), QuickEntry.Run(AppAction.ToggleFloatingKeys))
        assertTrue(deep.runs(AppAction.ToggleFloatingKeys))
    }

    @Test
    fun eachCloseAsksInAMenuOfItsOwn() {
        val confirm = first.at(listOf(0, 0, 1)) as QuickEntry.Menu
        assertEquals(Words.ActionName(AppAction.CloseWorkspace), confirm.name)
        assertEquals(Words.Given(GivenWords.ConfirmClose), confirm.note)
        assertEquals(
            listOf(AppAction.CloseWorkspace, AppAction.CloseMenu),
            confirm.items.map { (it as QuickEntry.Run).action },
        )
    }

    @Test
    fun menusHaveTheirOwnNumbers() {
        val numbers = mutableListOf<Int>()

        fun walk(list: List<QuickEntry>) {
            for (entry in list) {
                if (entry is QuickEntry.Menu) {
                    numbers += entry.number
                    walk(entry.items)
                }
            }
        }
        walk(first.buttons)
        assertEquals(numbers.distinct(), numbers)
        assertEquals(numbers.max() + 1, first.nextMenuNumber())
    }

    @Test
    fun aPlaceIsAPath() {
        assertEquals(AppAction.SplitPaneRight, (first.at(listOf(0, 1, 0)) as QuickEntry.Run).action)
        assertNull(first.at(listOf(0, 9)))
        assertNull(first.at(listOf(0, 1, 0, 0)))
    }

    @Test
    fun anItemIsAddedMovedAndRemovedInItsMenu() {
        val tab = listOf(0, 2)
        val added = first.added(tab, QuickEntry.Run(AppAction.RenameTab))
        assertEquals(AppAction.RenameTab, (added.at(tab + 2) as QuickEntry.Run).action)
        val moved = added.moved(tab + 2, -2)
        assertEquals(AppAction.RenameTab, (moved.at(tab + 0) as QuickEntry.Run).action)
        assertEquals(moved, moved.moved(tab + 0, -1))
        val removed = moved.removed(tab + 0)
        assertEquals(first, removed)
    }

    @Test
    fun aButtonIsAddedLast() {
        val added = first.added(emptyList(), QuickEntry.Run(AppAction.NewTab, icon = IconRef.Tasty("plus")))
        assertEquals(2, added.buttons.size)
        assertEquals(AppAction.NewTab, (added.at(listOf(1)) as QuickEntry.Run).action)
    }

    @Test
    fun theSvgsNoButtonUsesAreSweptAway() {
        val used = UserIcon("a.svg", colored = false)
        val unused = UserIcon("b.svg", colored = true)
        val easy =
            first
                .added(emptyList(), QuickEntry.Run(AppAction.NewTab, icon = IconRef.User("a.svg")))
                .copy(icons = mapOf("a.svg" to used, "b.svg" to unused))
        assertEquals(setOf("a.svg"), easy.usedIcons())
        assertEquals(mapOf("a.svg" to used), easy.swept().icons)
    }

    @Test
    fun theSvgsOfMenuItemsAreKeptAtEveryLevel() {
        val files = (1..EasyControls.MAX_LEVEL).map { "level$it.svg" }
        // The menu at each level holds an item with an icon of its own, and the menu one level down.
        val button =
            files.foldRight(null as QuickEntry.Menu?) { file, inner ->
                val item = QuickEntry.Run(AppAction.NewTab, icon = IconRef.User(file))
                QuickEntry.Menu(1, listOfNotNull(item, inner?.copy(icon = IconRef.User("menu-$file"))))
            }
        val used = files + files.dropLast(1).map { "menu-$it" }
        val easy =
            EasyControls(
                buttons = listOfNotNull(button),
                icons = (used + "unused.svg").associateWith { UserIcon(it, colored = false) },
            )
        assertEquals(used.toSet(), easy.usedIcons())
        assertEquals(used.toSet(), easy.swept().icons.keys)
    }

    @Test
    fun aMenuCountsTheItemsOfItsMenus() {
        val button = first.buttons.single() as QuickEntry.Menu
        // 4 objects; under them 2 + 3 + 2 + 3 items; under each of the 4 closes 2 more.
        assertEquals(4 + 10 + 8, button.allItems())
    }
}
