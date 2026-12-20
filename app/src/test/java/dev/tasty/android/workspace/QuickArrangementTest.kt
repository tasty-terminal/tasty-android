package dev.tasty.android.workspace

import org.junit.Assert.assertEquals
import org.junit.Test

/** Which buttons the Easy controls bar shows and which go under `…`. */
class QuickArrangementTest {
    @Test
    fun allFitWhenThereIsASlotForEach() {
        val arrangement = QuickArrangement.of(3, 3)
        assertEquals(emptyList<Int>(), arrangement.more)
        assertEquals(listOf(0, 1, 2), arrangement.shown)
        assertEquals(3, arrangement.slots)
    }

    @Test
    fun theButtonsNearestTheLogoKeepTheirPlacesAndTheRestGoUnderMore() {
        val arrangement = QuickArrangement.of(5, 3)
        assertEquals(listOf(0, 1, 2), arrangement.more)
        assertEquals(listOf(3, 4), arrangement.shown)
        assertEquals(3, arrangement.slots)
    }

    @Test
    fun oneSlotHoldsOnlyMore() {
        val arrangement = QuickArrangement.of(2, 1)
        assertEquals(listOf(0, 1), arrangement.more)
        assertEquals(emptyList<Int>(), arrangement.shown)
        assertEquals(1, arrangement.slots)
    }

    @Test
    fun noButtonsTakeNoSlot() {
        assertEquals(0, QuickArrangement.of(0, 4).slots)
    }

    @Test
    fun theWorkspaceListIsTheLastButtonAndTakesASlot() {
        assertEquals(listOf(0, 1, QuickArrangement.LIST), QuickArrangement.of(2, 3, list = true).shown)
        val full = QuickArrangement.of(5, 3, list = true)
        assertEquals(listOf(0, 1, 2, 3), full.more)
        assertEquals(listOf(4, QuickArrangement.LIST), full.shown)
        assertEquals(listOf(0, QuickArrangement.LIST), QuickArrangement.of(1, 1, list = true).more)
        assertEquals(listOf(QuickArrangement.LIST), QuickArrangement.of(0, 1, list = true).shown)
    }
}
