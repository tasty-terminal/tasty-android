package dev.tasty.android.settings

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** The names of copies on a device, whose own tables say what reads as one character. */
@RunWith(AndroidJUnit4::class)
class LayoutNamesTest {
    private fun copyOf(name: String): String =
        Layouts(spare = listOf(Layout("a", name, LayoutSetup.of()))).freeName(name) { base, number -> "$base $number" }

    @Test
    fun aLongNameIsNotCutInsideACharacter() {
        // An e with its accent, a hand with the color of its skin, and a family of three.
        for (seen in listOf(
            "e\u0301",
            "\uD83D\uDC4D\uD83C\uDFFD",
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67",
        )) {
            val before = "a".repeat(30 - Layouts.lengthOf(seen))
            assertEquals("$before$seen 2", copyOf(before + seen + "aa"))
            assertEquals("${before}a 2", copyOf(before + "a" + seen + "a"))
        }
    }
}
