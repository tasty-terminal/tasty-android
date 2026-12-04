package dev.tasty.android.remote.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SizeLimitTest {
    private val mib = 1024L * 1024L

    @Test
    fun theLimitsOfImagesAndDocuments() {
        assertEquals(SizeLimit(10 * mib, 50 * mib), SizeLimit.IMAGE)
        assertEquals(SizeLimit(1 * mib, 8 * mib), SizeLimit.DOCUMENT)
    }

    @Test
    fun theStatedSizeAgainstTheConfirmSizeAndTheHardLimit() {
        val limit = SizeLimit.IMAGE
        assertEquals(SizeVerdict.Open(0u), limit.before(0u))
        assertEquals(SizeVerdict.Open((10 * mib).toULong()), limit.before((10 * mib).toULong()))
        assertEquals(SizeVerdict.Confirm((10 * mib + 1).toULong()), limit.before((10 * mib + 1).toULong()))
        assertEquals(SizeVerdict.Confirm((50 * mib).toULong()), limit.before((50 * mib).toULong()))
        assertEquals(SizeVerdict.TooLarge((50 * mib + 1).toULong()), limit.before((50 * mib + 1).toULong()))
        // The hard limit comes first, also for a size past what a signed 64-bit value holds.
        assertEquals(SizeVerdict.TooLarge(ULong.MAX_VALUE), limit.before(ULong.MAX_VALUE))
    }

    @Test
    fun anUnknownSizeHasNothingToConfirm() {
        assertEquals(SizeVerdict.Unknown, SizeLimit.IMAGE.before(null))
        assertEquals(SizeVerdict.Unknown, SizeLimit.DOCUMENT.before(null))
    }

    @Test
    fun aFileThatGrewWhileItWasReceivedIsPastTheLimitByItsCount() {
        val limit = SizeLimit.DOCUMENT
        // Stated small, counted past the limit.
        assertEquals(SizeVerdict.Open(100u), limit.before(100u))
        assertFalse(limit.isPast(8 * mib))
        assertTrue(limit.isPast(8 * mib + 1))
    }

    @Test
    fun theConfirmSizeIsWithinTheHardLimit() {
        assertThrows(IllegalArgumentException::class.java) { SizeLimit(2, 1) }
        assertThrows(IllegalArgumentException::class.java) { SizeLimit(-1, 1) }
        assertEquals(SizeVerdict.TooLarge(2u), SizeLimit(1, 1).before(2u))
    }

    @Test
    fun aShortPieceOfASequentialReadIsNotTheEnd() {
        assertFalse(ReadEnd.afterPiece(asked = 65536, got = 32768))
        assertFalse(ReadEnd.afterPiece(asked = 65536, got = 1))
        assertFalse(ReadEnd.afterPiece(asked = 65536, got = 65536))
        assertTrue(ReadEnd.afterPiece(asked = 65536, got = 0))
        assertThrows(IllegalArgumentException::class.java) { ReadEnd.afterPiece(asked = 0, got = 0) }
    }

    @Test
    fun aShortRangeIsTheEnd() {
        assertFalse(ReadEnd.afterRange(asked = 65536, got = 65536))
        assertTrue(ReadEnd.afterRange(asked = 65536, got = 65535))
        assertTrue(ReadEnd.afterRange(asked = 65536, got = 0))
        assertThrows(IllegalArgumentException::class.java) { ReadEnd.afterRange(asked = 0, got = 0) }
    }

    @Test
    fun readAllAsksForOneMoreThanTheLimitToSeeAnOverflow() {
        assertEquals((8 * mib + 1).toULong(), ReadEnd.readAllLimit(8 * mib))
        assertFalse(ReadEnd.readAllIsPast(8 * mib, (8 * mib).toInt()))
        assertTrue(ReadEnd.readAllIsPast(8 * mib, (8 * mib + 1).toInt()))
        assertFalse(ReadEnd.readAllIsPast(0, 0))
        assertTrue(ReadEnd.readAllIsPast(0, 1))
    }
}
