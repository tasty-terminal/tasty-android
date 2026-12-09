package dev.tasty.android.remote.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextureTargetTest {
    private fun longest(
        target: DecodeTarget,
        width: Int,
        height: Int,
    ): Int = target.sizeFor(width, height).let { (w, h) -> maxOf(w, h) }

    @Test
    fun anImageWhoseDecodeFitsTheTextureNeedsNoOther() {
        assertNull(textureTarget(4000, 3000, 4096))
        assertNull(textureTarget(4096, 1, 4096))
    }

    @Test
    fun aLongThinImageIsDecodedToTheTextureSide() {
        val target = textureTarget(100_000, 100, 4096)!!
        val longest = longest(target, 100_000, 100)
        assertTrue("$longest", longest in 4000..4096)
    }

    @Test
    fun aLargeImageScaledByTheDecodeTargetIsScaledFurther() {
        val (drawnWidth, _) = DecodeTarget.DRAWABLE.sizeFor(20_000, 20_000)
        assertTrue(drawnWidth > 4096)
        val target = textureTarget(20_000, 20_000, 4096)!!
        assertTrue(target.bytes < DecodeTarget.DRAWABLE.bytes)
        assertTrue(longest(target, 20_000, 20_000) in 4000..4096)
    }

    @Test
    fun aSideOfOnePixelStillGivesATarget() {
        val target = textureTarget(1000, 10, 1)!!
        assertEquals(1, longest(target, 1000, 10))
    }
}
