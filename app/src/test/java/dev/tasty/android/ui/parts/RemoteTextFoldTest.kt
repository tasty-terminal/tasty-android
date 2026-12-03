package dev.tasty.android.ui.parts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteTextFoldTest {
    @Test
    fun eightRowsShowWhileFolded() {
        assertEquals(8, RemoteTextFold.ROWS)
    }

    @Test
    fun aTextOfUpToEightRowsDoesNotFold() {
        assertFalse(RemoteTextFold.tall(0))
        assertFalse(RemoteTextFold.tall(1))
        assertFalse(RemoteTextFold.tall(8))
    }

    @Test
    fun aTextOfMoreThanEightRowsFolds() {
        assertTrue(RemoteTextFold.tall(9))
        assertTrue(RemoteTextFold.tall(400))
    }
}
