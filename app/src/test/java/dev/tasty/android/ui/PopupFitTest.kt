package dev.tasty.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** How a list popup stands in an area of any height, and where its list opens. One pixel is one dp here. */
class PopupFitTest {
    private fun lengths(
        title: Int = 48,
        note: Int = 0,
        foot: Int = 0,
    ) = PopupLengths(row = 48, border = 1, margin = 16, title = title, note = note, foot = foot)

    private fun row(enabled: Boolean = true) = PopupItem.Action("row", enabled = enabled) {}

    private val heading = PopupItem.Heading("heading")

    @Test
    fun asManyWholeRowsStandAsFit() {
        val all = lengths(note = 60)
        assertEquals(PopupFit(16, 3), fitRows(free = 600, count = 3, all))
        assertEquals(PopupFit(16, 2), fitRows(free = 34 + 48 + 60 + 2 * 48, count = 3, all))
        assertEquals(PopupFit(16, 1), fitRows(free = 34 + 48 + 60 + 2 * 48 - 1, count = 3, all))
        assertEquals(PopupFit(16, 1), fitRows(free = 600, count = 0, all))
    }

    @Test
    fun theNoteTheMarginAndTheTitleGiveWayInTurn() {
        val all = lengths(note = 60)
        val withNote = 34 + 48 + 60 + 48
        assertEquals(PopupFit(16, 1), fitRows(withNote, 3, all))
        // Without the note there can be room for more than one row.
        assertEquals(PopupFit(16, 2, note = false), fitRows(withNote - 1, 3, all))
        assertEquals(PopupFit(16, 1, note = false), fitRows(130, 3, all))
        assertEquals(PopupFit(15, 1, note = false), fitRows(129, 3, all))
        assertEquals(PopupFit(14, 1, note = false), fitRows(126, 3, all))
        assertEquals(PopupFit(0, 1, note = false), fitRows(98, 3, all))
        assertEquals(PopupFit(16, 1, title = false, note = false), fitRows(97, 3, all))
        assertEquals(PopupFit(0, 1, title = false, note = false), fitRows(50, 3, all))
        assertEquals(PopupFit(0, 1, title = false, note = false), fitRows(20, 3, all))
    }

    @Test
    fun theRowUnderTheListDoesNotGiveWay() {
        val all = lengths(foot = 48)
        assertEquals(PopupFit(16, 1), fitRows(178, 3, all))
        assertEquals(PopupFit(0, 1, note = false), fitRows(146, 3, all))
        assertEquals(PopupFit(1, 1, title = false, note = false), fitRows(100, 3, all))
        assertEquals(98, all.least)
        assertEquals(50, lengths(note = 60).least)
    }

    @Test
    fun aListOpensAtItsTopOrWhereARowCanBePicked() {
        assertEquals(0, firstPick(listOf(row(), row())))
        assertEquals(2, firstPick(listOf(heading, row(enabled = false), row())))
        assertEquals(0, firstPick(listOf(heading, row(enabled = false))))
        assertEquals(0, firstPick(emptyList()))
        assertEquals(1, openAt(shown = 1, rows = 1))
        assertEquals(0, openAt(shown = 1, rows = 2))
        assertEquals(2, openAt(shown = 4, rows = 3))
    }

    @Test
    fun whatIsInViewCanBePickedOrNot() {
        val items = listOf(heading, row(), row(enabled = false), row(enabled = false))
        assertFalse(picksInView(items, first = 0, rows = 1))
        assertTrue(picksInView(items, first = 0, rows = 2))
        assertFalse(picksInView(items, first = 2, rows = 2))
        // A taller list cannot stay that far down.
        assertTrue(picksInView(items, first = 2, rows = 3))
        assertFalse(picksInView(emptyList(), first = 0, rows = 1))
    }
}
