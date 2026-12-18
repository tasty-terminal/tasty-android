package dev.tasty.android.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The floating keys' grid and the edits the pages make, and where the pad goes on one axis. */
class FloatingKeysTest {
    private val first = FloatingKeys.FIRST

    private fun names(pad: FloatingKeys) = pad.keys.map { it?.chord?.key }

    @Test
    fun theFirstSetupIsOnWithPagesAndArrows() {
        assertTrue(first.on)
        assertEquals(2 to 3, first.rows to first.cols)
        assertEquals(listOf("pagedown", "up", "pageup", "left", "down", "right"), names(first))
        assertTrue(first.copy(on = false).isFirst)
        assertFalse(first.with(0, 0, null).isFirst)
    }

    @Test
    fun aKeyKeepsItsRowAndColumnAtAnotherSize() {
        val larger = first.resized(3, 4)
        assertEquals("left", larger.at(1, 0)?.chord?.key)
        assertNull(larger.at(0, 3))
        assertEquals(first, larger.resized(2, 3))
        assertEquals(0, first.lostAt(3, 4))
        assertEquals(2, first.lostAt(2, 2))
        assertEquals(listOf("pagedown", "up", "left", "down"), names(first.resized(2, 2)))
    }

    @Test
    fun movingAKeySwapsItWithItsNeighbor() {
        val moved = first.with(0, 1, null).swapped(0, 0, 0, 1)
        assertNull(moved.at(0, 0))
        assertEquals("pagedown", moved.at(0, 1)?.chord?.key)
        assertEquals(first, first.swapped(0, 0, -1, 0))
    }

    @Test
    fun aPadSnapsToAnEdgeItIsNear() {
        assertEquals(PadAxis.Start, PadAxis.moved(at = 8f, size = 100f, area = 300f, snap = 8f))
        assertEquals(PadAxis.End, PadAxis.moved(at = 192f, size = 100f, area = 300f, snap = 8f))
        assertEquals(PadAxis.End, PadAxis.moved(at = 900f, size = 100f, area = 300f, snap = 8f))
        assertEquals(PadAxis.Free(0.5f), PadAxis.moved(at = 100f, size = 100f, area = 300f, snap = 8f))
    }

    @Test
    fun theKeyboardMovesAFreePadOnlyAsFarAsItMust() {
        val low = PadAxis.Free(0.75f)
        assertEquals(300f, low.offset(size = 100f, area = 500f), 0.01f)
        assertEquals(200f, low.offset(size = 100f, area = 300f, whole = 500f), 0.01f)
        assertEquals(100f, PadAxis.Free(0.25f).offset(size = 100f, area = 300f, whole = 500f), 0.01f)
        assertEquals(200f, PadAxis.End.offset(size = 100f, area = 300f, whole = 500f), 0.01f)
    }

    @Test
    fun aPadMovedWithTheKeyboardOpenStaysWhereItWasPut() {
        val place = PadAxis.moved(at = 100f, size = 100f, area = 300f, snap = 8f, whole = 500f)
        assertEquals(100f, place.offset(size = 100f, area = 300f, whole = 500f), 0.01f)
        assertEquals(100f, place.offset(size = 100f, area = 500f), 0.01f)
    }

    @Test
    fun aPadLongerThanItsAreaShowsEitherEnd() {
        assertEquals(0f, PadAxis.Start.offset(size = 300f, area = 200f), 0.01f)
        assertEquals(-100f, PadAxis.End.offset(size = 300f, area = 200f), 0.01f)
        val middle = PadAxis.moved(at = -50f, size = 300f, area = 200f, snap = 8f)
        assertEquals(-50f, middle.offset(size = 300f, area = 200f), 0.01f)
    }
}
