package dev.tasty.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Where a popup too tall for its room ends, so that no line of text and no button is cut. */
class CutTest {
    private val parts = listOf(Part(16, 36), Part(36, 56), Part(64, 108), Part(116, 160), Part(168, 212))

    @Test
    fun aRunThatFitsIsNotCut() {
        assertNull(Cut.of(parts, 228, 228))
    }

    @Test
    fun itEndsUnderAWholePartAndItsEndRestsOnATop() {
        // 120 would cut the second button: it ends under the first, and 228 - 108 = 120 is in the second.
        assertEquals(Cut(height = 108, tail = 48), Cut.of(parts, 228, 120))
    }

    @Test
    fun aRoomWithoutAWholePartIsUsedAsItIs() {
        assertEquals(Cut(height = 30, tail = 0), Cut.of(parts, 228, 30))
    }

    @Test
    fun theScrollRestsWhereNeitherEdgeCutsAPart() {
        val cut = checkNotNull(Cut.of(parts, 228, 120))
        // On 16, 36 and 64 the lower edge cuts a button. The second button is whole at neither end, so its top is a place.
        assertEquals(listOf(0, 116, 168), cut.rests(parts, 228))
    }
}
