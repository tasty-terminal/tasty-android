package dev.tasty.android.ui.remote

import org.junit.Assert.assertEquals
import org.junit.Test

class ImageZoomTest {
    @Test
    fun aSmallImageIsNotEnlarged() {
        assertEquals(1f, fitZoom(100, 50, 1000f, 1000f))
    }

    @Test
    fun aLargeImageFitsByItsTighterSide() {
        assertEquals(0.5f, fitZoom(2000, 1000, 1000f, 1000f))
        assertEquals(0.25f, fitZoom(1000, 4000, 1000f, 1000f))
    }

    @Test
    fun noAreaYetLeavesTheImageAsItIs() {
        assertEquals(1f, fitZoom(2000, 1000, 0f, 0f))
        assertEquals(1f, fitZoom(0, 0, 1000f, 1000f))
    }
}
