package dev.tasty.android.workspace

import androidx.compose.ui.unit.dp
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.BayWidget.Buttons
import dev.tasty.android.settings.BayWidget.Logo
import dev.tasty.android.settings.BayWidget.Workspaces
import dev.tasty.android.settings.BayWidth
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.LayoutBay
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.ShownLayout
import org.junit.Assert.assertEquals
import org.junit.Test

/** How a bay shares its length among its widgets. The numbers are the design's. */
class BayLayoutTest {
    private fun share(
        height: Int,
        widgets: List<BayWidget>,
        workspaces: Int,
        buttons: Int = 0,
        narrow: Boolean = false,
    ) = BayShare.of(height.dp, widgets, workspaces, buttons, narrow)

    @Test
    fun lettersTellWorkspacesApart() {
        assertEquals("W1", initials("Workspace 1"))
        assertEquals("W12", initials("Workspace 12"))
        assertEquals("ta", initials("tasty"))
        assertEquals("빌드", initials("빌드 서버"))
        assertEquals("😀a", initials("😀abc"))
        assertEquals("x", initials("x"))
    }

    @Test
    fun allShowWhenThereIsRoom() {
        val share = share(380, listOf(Logo, Workspaces, Buttons), workspaces = 3, buttons = 2)
        assertEquals(BayShare(slots = 2, rows = 2, scrolls = true, whole = false), share)
        val taller = share(480, listOf(Logo, Workspaces, Buttons), workspaces = 3, buttons = 2)
        assertEquals(BayShare(slots = 2, rows = 3, scrolls = false, whole = false), taller)
    }

    @Test
    fun theButtonsTakeHalfOfTheRoomAtMostBesideTheList() {
        assertEquals(4, share(560, listOf(Logo, Workspaces, Buttons), workspaces = 3, buttons = 10).slots)
        assertEquals(9, share(500, listOf(Buttons), workspaces = 3, buttons = 10).slots)
        assertEquals(0, share(500, listOf(Buttons), workspaces = 3, buttons = 0).slots)
    }

    @Test
    fun theLaneOfANarrowSidebarTakesOneRow() {
        val wide = share(480, listOf(Logo, Workspaces), workspaces = 12)
        assertEquals(BayShare(slots = 0, rows = 6, scrolls = true, whole = false), wide)
        assertEquals(5, share(480, listOf(Logo, Workspaces), workspaces = 12, narrow = true).rows)
    }

    @Test
    fun withNoRoomForOneRowTheWholeBayScrolls() {
        assertEquals(true, share(160, listOf(Logo, Workspaces), workspaces = 3).whole)
        assertEquals(false, share(60, listOf(Logo, Buttons), workspaces = 3, buttons = 3).whole)
    }

    @Test
    fun aRowOfButtonsHasWhatTheOtherCellsLeave() {
        assertEquals(6, acrossSlots(360.dp, listOf(Logo, Buttons)))
        assertEquals(7, acrossSlots(360.dp, listOf(Buttons)))
        assertEquals(1, acrossSlots(60.dp, listOf(Logo, Buttons)))
    }

    @Test
    fun theButtonsAreCountedWhereTheyStand() {
        fun shown(vararg bays: Pair<Edge, LayoutBay>) = ShownLayout(LayoutSetup.of(bays.toMap()))
        val plain = shown()
        assertEquals(quickSlots(360.dp), plain.buttonSlots(360.dp, 800.dp, 10))
        val bottom = shown(Edge.Bottom to LayoutBay(on = true, widgets = listOf(Buttons)))
        assertEquals(7, bottom.buttonSlots(360.dp, 800.dp, 10))
        val left = shown(Edge.Left to LayoutBay(on = true, width = BayWidth.Narrow, widgets = listOf(Buttons)))
        assertEquals(9, left.buttonSlots(360.dp, 500.dp, 10))
    }
}
