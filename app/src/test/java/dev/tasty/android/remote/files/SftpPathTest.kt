package dev.tasty.android.remote.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SftpPathTest {
    @Test
    fun aNameIsJoinedWithOneSeparator() {
        assertEquals("/home/dev/a.txt", SftpPath.join("/home/dev", "a.txt"))
        assertEquals("/home/dev/a.txt", SftpPath.join("/home/dev/", "a.txt"))
        assertEquals("/a.txt", SftpPath.join("/", "a.txt"))
        assertEquals("work/a.txt", SftpPath.join("work", "a.txt"))
        assertEquals("a.txt", SftpPath.join("", "a.txt"))
    }

    @Test
    fun aWindowsServersPathFollowsTheSameRule() {
        assertEquals("/C:/Users/dev", SftpPath.join("/C:/Users", "dev"))
        assertEquals("/C:/Users", SftpPath.parent("/C:/Users/dev"))
        assertEquals("/C:", SftpPath.parent("/C:/Users"))
        assertEquals("/", SftpPath.parent("/C:"))
        assertEquals("/", SftpPath.parent("/C:/"))
    }

    @Test
    fun onlyOneEntryNameIsJoined() {
        for (name in listOf("", "a/b", ".", "..", "/")) {
            assertThrows(name, IllegalArgumentException::class.java) { SftpPath.join("/home", name) }
        }
        // Spaces, a dot at the start, a backslash and a replacement character are names.
        for (name in listOf(" a ", ".hidden", "a\\b", "x\uFFFDy", "...")) {
            assertTrue(name, SftpPath.isEntryName(name))
        }
    }

    @Test
    fun theParentOfAPath() {
        assertEquals("/home", SftpPath.parent("/home/dev"))
        assertEquals("/", SftpPath.parent("/home"))
        assertEquals("/home", SftpPath.parent("/home/dev/"))
        assertEquals("/home", SftpPath.parent("/home//dev"))
        assertEquals("/", SftpPath.parent("//home"))
        assertEquals("work", SftpPath.parent("work/a"))
        assertNull(SftpPath.parent("/"))
        assertNull(SftpPath.parent("//"))
        assertNull(SftpPath.parent(""))
        assertNull(SftpPath.parent("work"))
    }

    @Test
    fun theNameOfAPath() {
        assertEquals("dev", SftpPath.name("/home/dev"))
        assertEquals("dev", SftpPath.name("/home/dev/"))
        assertEquals("a.png", SftpPath.name("a.png"))
        assertNull(SftpPath.name("/"))
        assertNull(SftpPath.name(""))
    }

    @Test
    fun joinAndParentAreInverse() {
        for (folder in listOf("/", "/home", "/home/dev", "/C:/Users")) {
            val joined = SftpPath.join(folder, "x")
            assertEquals(folder, SftpPath.parent(joined))
            assertEquals("x", SftpPath.name(joined))
        }
        assertFalse(SftpPath.isEntryName("a/"))
    }
}
