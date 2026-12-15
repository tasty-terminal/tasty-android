package dev.tasty.android.workspace

import org.junit.Assert.assertEquals
import org.junit.Test

class FolderNameTest {
    @Test
    fun theTabOfExplorerShowsTheLastPartOfTheFolder() {
        assertEquals("src", folderName("/home/dev/src"))
        assertEquals("src", folderName("/home/dev/src/"))
        assertEquals("C:", folderName("/C:"))
        assertEquals("/", folderName("/"))
    }
}
