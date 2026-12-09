package dev.tasty.android.ui.remote

import dev.tasty.android.remote.git.StatusEntry
import dev.tasty.android.remote.git.StatusRecord
import org.junit.Assert.assertEquals
import org.junit.Test

/** The rows of the Git page's lists. */
class GitPageRowsTest {
    @Test
    fun twoStatusRowsThatShowTheSamePathHaveTheirOwnKeys() {
        // Two names that are not UTF-8 read as the same text with replacement characters.
        val shown = "caf�.txt"
        val entries =
            listOf(
                StatusEntry(StatusRecord.Untracked, '?', '?', shown, pathsAreUtf8 = false),
                StatusEntry(StatusRecord.Untracked, '?', '?', shown, pathsAreUtf8 = false),
                StatusEntry(StatusRecord.Changed, '.', 'M', "a.txt"),
            )
        val keys = statusKeys(entries)
        assertEquals(entries.size, keys.toSet().size)
    }
}
