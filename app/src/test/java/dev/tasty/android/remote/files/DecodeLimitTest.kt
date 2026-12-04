package dev.tasty.android.remote.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DecodeLimitTest {
    private val limit = DecodeLimit.IMAGE

    @Test
    fun theViewersLimit() {
        assertEquals(DecodeLimit(8192, 40_000_000L), DecodeLimit.IMAGE)
    }

    @Test
    fun withinBothLimits() {
        assertEquals(DecodeVerdict.Fits, limit.check(1, 1))
        assertEquals(DecodeVerdict.Fits, limit.check(8192, 4882))
        assertEquals(DecodeVerdict.Fits, limit.check(6324, 6324))
        assertEquals(DecodeVerdict.Fits, limit.check(8000, 5000))
    }

    @Test
    fun aSidePastTheLimit() {
        assertEquals(DecodeVerdict.TooLarge(DecodeExcess.Side), limit.check(8193, 1))
        assertEquals(DecodeVerdict.TooLarge(DecodeExcess.Side), limit.check(1, 8193))
        assertEquals(DecodeVerdict.TooLarge(DecodeExcess.Side), limit.check(Int.MAX_VALUE.toLong(), 1))
    }

    @Test
    fun sidesWithinTheLimitButTooManyPixels() {
        // 6400 × 6400 is 40,960,000 pixels.
        assertEquals(DecodeVerdict.TooLarge(DecodeExcess.Pixels), limit.check(6400, 6400))
        assertEquals(DecodeVerdict.TooLarge(DecodeExcess.Pixels), limit.check(8192, 8192))
        assertEquals(DecodeVerdict.TooLarge(DecodeExcess.Pixels), limit.check(8000, 5001))
    }

    @Test
    fun theProductDoesNotWrap() {
        // In 32 bits 65536 × 65536 wraps to 0; the side check and the 64-bit product keep it out.
        assertEquals(DecodeVerdict.TooLarge(DecodeExcess.Side), limit.check(65536, 65536))
        val wide = DecodeLimit(side = Int.MAX_VALUE, pixels = 40_000_000L)
        assertEquals(DecodeVerdict.TooLarge(DecodeExcess.Pixels), wide.check(65536, 65536))
        val most = Int.MAX_VALUE.toLong()
        assertEquals(DecodeVerdict.TooLarge(DecodeExcess.Pixels), wide.check(most, most))
    }

    @Test
    fun noUsableSize() {
        assertEquals(DecodeVerdict.NoSize, limit.check(0, 10))
        assertEquals(DecodeVerdict.NoSize, limit.check(10, 0))
        assertEquals(DecodeVerdict.NoSize, limit.check(-1, 10))
    }

    @Test
    fun theDrawableTargetIsOneHundredMiBOfArgb() {
        assertEquals(100L * 1024 * 1024, DecodeTarget.DRAWABLE.bytes)
        assertEquals(100L * 1024 * 1024 / 4, DecodeTarget.DRAWABLE.pixels)
        // Every image within the limit that a canvas could refuse is past the target.
        assertTrue(limit.pixels * 4 > 100L * 1024 * 1024)
    }

    @Test
    fun anImageThatFitsKeepsItsSize() {
        val target = DecodeTarget.DRAWABLE
        assertEquals(5000 to 5000, target.sizeFor(5000, 5000))
        assertEquals(8192 to 1, target.sizeFor(8192, 1))
        assertEquals(5120 to 5120, target.sizeFor(5120, 5120))
    }

    @Test
    fun aLargerImageIsScaledDownKeepingItsShape() {
        val target = DecodeTarget.DRAWABLE
        for ((width, height) in listOf(6400 to 6250, 8192 to 4882, 5200 to 5200, 8192 to 8192, 5121 to 5121)) {
            val (w, h) = target.sizeFor(width, height)
            val label = "${width}x$height -> ${w}x$h"
            assertTrue(label, w.toLong() * h <= target.pixels)
            assertTrue(label, (w + 1).toLong() * (h + 1) > target.pixels)
            val kept = (w.toDouble() / h) / (width.toDouble() / height)
            assertTrue(label, Math.abs(kept - 1) < 0.01)
        }
    }

    @Test
    fun theSmallestTargetsGiveSidesOfAtLeastOne() {
        assertEquals(1 to 1, DecodeTarget(4).sizeFor(10, 10))
        assertEquals(1 to 3, DecodeTarget(12).sizeFor(1, 10))
        assertEquals(20 to 5, DecodeTarget(400).sizeFor(40, 10))
    }

    @Test
    fun aTargetIsJudgedInBytes() {
        val target = DecodeTarget(1000)
        assertEquals(250L, target.pixels)
        assertTrue(target.holds(1000))
        assertFalse(target.holds(1001))
        // The same pixels as an RGBA_F16 bitmap (8 bytes each) are past it.
        val (w, h) = target.sizeFor(100, 100)
        assertFalse(target.holds(w.toLong() * h * 8))
        assertTrue(target.holds(w.toLong() * h * DecodeTarget.BYTES_PER_PIXEL))
    }

    @Test
    fun aCallerMayOnlyMakeTheTargetSmaller() {
        assertEquals(DecodeTarget(1200), DecodeTarget(1200).drawable())
        assertEquals(DecodeTarget.DRAWABLE, DecodeTarget.DRAWABLE.drawable())
        assertEquals(DecodeTarget.DRAWABLE, DecodeTarget(DecodeTarget.DRAWABLE.bytes + 1).drawable())
        assertEquals(DecodeTarget.DRAWABLE, DecodeTarget(Long.MAX_VALUE).drawable())
    }

    @Test
    fun aTargetOfLessThanOnePixelIsRefused() {
        assertThrows(IllegalArgumentException::class.java) { DecodeTarget(3) }
    }
}
