package dev.tasty.android.terminal

import dev.tasty.android.terminal.TerminalNotice.ELLIPSIS
import dev.tasty.android.terminal.TerminalNotice.MAX_ROWS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalNoticeTest {
    /**
     * Lines of [columns] characters, broken at spaces, and inside a word only when the word is
     * longer than a line: a stand-in for the view's line breaker.
     */
    private fun wrapAt(columns: Int): (String) -> List<String> =
        { text ->
            val lines = mutableListOf<String>()
            var line = ""
            for (word in text.split(" ").filter { it.isNotEmpty() }) {
                var rest = word
                if (line.isNotEmpty() && line.length + 1 + rest.length <= columns) {
                    line += " $rest"
                    continue
                }
                if (line.isNotEmpty()) lines += line
                while (rest.length > columns) {
                    lines += rest.take(columns)
                    rest = rest.drop(columns)
                }
                line = rest
            }
            if (line.isNotEmpty() || lines.isEmpty()) lines += line
            lines
        }

    private val lead = "Could not start the shell: "
    private val action = "Tap to try again."
    private val longReason =
        "spawn /data/user/0/io.github.tasty_terminal.tasty/files/usr/bin/login: No such file or directory (os error 2)"

    @Test
    fun theExitedNoticeIsDrawnWholeEvenPastTheCap() {
        val rows = TerminalNotice.exited("Shell exited. Tap to start a new one.", wrapAt(10))
        assertEquals(listOf("Shell", "exited.", "Tap to", "start a", "new one."), rows)
    }

    @Test
    fun aShortReasonIsDrawnWholeWithTheActionOnItsOwnRow() {
        val rows = TerminalNotice.startFailed(lead, "Permission denied (os error 13)", action, wrapAt(80))
        assertEquals(listOf("Could not start the shell: Permission denied (os error 13)", action), rows)
    }

    @Test
    fun aLongReasonIsCutAtItsEndToFitTheCap() {
        val wrap = wrapAt(40)
        val rows = TerminalNotice.startFailed(lead, longReason, action, wrap)
        assertEquals(MAX_ROWS, rows.size)
        assertEquals(action, rows.last())
        val words = rows.dropLast(1).joinToString(" ")
        assertTrue(words, words.startsWith(lead.trimEnd()))
        assertTrue(words, words.endsWith(ELLIPSIS))
        // The cut keeps as much of the reason as fits: one more character no longer does.
        val kept = words.removePrefix(lead).removeSuffix(ELLIPSIS)
        assertTrue(kept, longReason.startsWith(kept))
        val oneMore = lead + longReason.substring(0, kept.length + 1).trimEnd() + ELLIPSIS
        assertTrue(wrap(oneMore).size > MAX_ROWS - 1)
    }

    @Test
    fun aLongWordInTheReasonBreaksWhereTheLineEnds() {
        val rows = TerminalNotice.startFailed(lead, longReason, action, wrapAt(20))
        assertEquals(MAX_ROWS, rows.size)
        assertTrue(rows.all { it.length <= 20 })
        assertEquals(action, rows.last())
    }

    @Test
    fun anEmptyReasonDrawsNothingAndNoEllipsis() {
        val rows = TerminalNotice.startFailed(lead, "", action, wrapAt(80))
        assertEquals(listOf("Could not start the shell:", action), rows)
        assertFalse(rows.any { it.contains(ELLIPSIS) })
    }

    @Test
    fun anEmptyReasonComesBeforeTheCap() {
        val rows = TerminalNotice.startFailed(lead, "", action, wrapAt(8))
        assertFalse(rows.any { it.contains(ELLIPSIS) })
        assertEquals(wrapAt(8)(lead.trimEnd()) + wrapAt(8)(action), rows)
    }

    @Test
    fun whenTastyWordsAloneNeedMoreRowsTheNoticeGrowsAndTheReasonIsOnlyTheEllipsis() {
        val wrap = wrapAt(8)
        val rows = TerminalNotice.startFailed(lead, longReason, action, wrap)
        assertEquals(wrap(lead + ELLIPSIS) + wrap(action), rows)
        assertTrue(rows.size > MAX_ROWS)
        assertFalse(rows.joinToString(" ").contains("spawn"))
    }

    @Test
    fun theCutNeverSplitsACharacterOfTwoCodeUnits() {
        val reason = "😀".repeat(60)
        val rows = TerminalNotice.startFailed(lead, reason, action, wrapAt(40))
        val words = rows.dropLast(1).joinToString("")
        assertTrue(words.endsWith(ELLIPSIS))
        val kept = words.removeSuffix(ELLIPSIS).substringAfter(":").trim()
        assertEquals(0, kept.length % 2)
        assertTrue(kept.isNotEmpty())
        assertEquals(kept.length, kept.codePointCount(0, kept.length) * 2)
    }

    @Test
    fun theLeadIsTheTemplateBeforeAReasonMarkThatComesLast() {
        assertEquals("Could not start the shell: ", TerminalNotice.lead("Could not start the shell: %1\$s"))
        assertEquals("无法启动 Shell：", TerminalNotice.lead("无法启动 Shell：%1\$s"))
        assertNull(TerminalNotice.lead("%1\$s: could not start the shell"))
    }
}
