package dev.tasty.android.ui.parts

import org.junit.Assert.assertEquals
import org.junit.Test

class LanePlaceTest {
    @Test
    fun aListAllInViewIsWholeAtItsStart() {
        assertEquals(LanePlace(1f, 0f), LanePlace.of(first = 0, visible = 5, total = 5))
        assertEquals(LanePlace(1f, 0f), LanePlace.of(first = 0, visible = 0, total = 0))
    }

    @Test
    fun theShareIsTheItemsInViewOverAllItems() {
        assertEquals(0.25f, LanePlace.of(first = 0, visible = 5, total = 20).share, 1e-6f)
    }

    @Test
    fun thePlaceRunsFromTheStartToTheEnd() {
        assertEquals(0f, LanePlace.of(first = 0, visible = 5, total = 20).at, 1e-6f)
        assertEquals(0.4f, LanePlace.of(first = 6, visible = 5, total = 20).at, 1e-6f)
        assertEquals(1f, LanePlace.of(first = 15, visible = 5, total = 20).at, 1e-6f)
    }

    @Test
    fun aListWithNoWholeItemInViewCountsOne() {
        val place = LanePlace.of(first = 3, visible = 0, total = 4)
        assertEquals(0.25f, place.share, 1e-6f)
        assertEquals(1f, place.at, 1e-6f)
    }

    @Test
    fun contentThatFitsItsAreaIsWholeAtItsStart() {
        assertEquals(LanePlace(1f, 0f), LanePlace.ofScroll(value = 0, most = 0, viewport = 600))
        assertEquals(LanePlace(1f, 0f), LanePlace.ofScroll(value = 0, most = 300, viewport = 0))
    }

    @Test
    fun theShareOfScrolledContentIsTheAreaOverTheContent() {
        assertEquals(0.25f, LanePlace.ofScroll(value = 0, most = 1800, viewport = 600).share, 1e-6f)
    }

    @Test
    fun thePlaceOfScrolledContentRunsFromTheStartToTheEnd() {
        assertEquals(0f, LanePlace.ofScroll(value = 0, most = 1800, viewport = 600).at, 1e-6f)
        assertEquals(0.5f, LanePlace.ofScroll(value = 900, most = 1800, viewport = 600).at, 1e-6f)
        assertEquals(1f, LanePlace.ofScroll(value = 1800, most = 1800, viewport = 600).at, 1e-6f)
    }
}
