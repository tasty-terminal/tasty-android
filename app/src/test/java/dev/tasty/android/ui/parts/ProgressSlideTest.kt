package dev.tasty.android.ui.parts

import org.junit.Assert.assertEquals
import org.junit.Test

class ProgressSlideTest {
    private fun assertPart(
        start: Float,
        length: Float,
        part: BarPart,
    ) {
        assertEquals(start, part.start, 1e-6f)
        assertEquals(length, part.length, 1e-6f)
    }

    @Test
    fun aValueFillsItsShareFromTheStart() {
        assertPart(0f, 0.4f, ProgressSlide.part(0.4f, at = 0.9f))
    }

    @Test
    fun aValueIsKeptBetweenNoneAndAll() {
        assertPart(0f, 0f, ProgressSlide.part(-1f, at = 0f))
        assertPart(0f, 1f, ProgressSlide.part(7f, at = 0f))
    }

    @Test
    fun theSlidingPartIsAThirdOfTheBar() {
        assertPart(0f, 1f / 3f, ProgressSlide.part(null, at = 0f))
    }

    @Test
    fun theSlidingPartEndsAtTheBarsEnd() {
        val part = ProgressSlide.part(null, at = 1f)
        assertEquals(1f, part.start + part.length, 1e-6f)
    }

    @Test
    fun theStillPartStandsThreeTenthsOfItsWay() {
        assertPart(0.2f, 1f / 3f, ProgressSlide.part(null, ProgressSlide.STILL_AT))
    }
}
