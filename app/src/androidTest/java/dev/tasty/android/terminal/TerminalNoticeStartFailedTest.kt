package dev.tasty.android.terminal

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.terminal.NoticeViews.bare
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The notice of a shell that could not start, in every language, at half of a 320 dp phone and at
 * the device's whole width: Tasty's words and the tap line are drawn whole, only the system's
 * reason is cut, with an ellipsis, and the notice keeps to three rows unless Tasty's words alone
 * need more.
 */
@RunWith(AndroidJUnit4::class)
class TerminalNoticeStartFailedTest {
    /** The lines of the notice: with no shell, the notice is all the view draws. */
    private fun lines(view: TerminalView): List<DrawnText> = NoticeViews.draw(view).texts

    /** Checks the notice the view draws for [reason] against the rules of the start failure. */
    private fun check(
        tag: String,
        view: TerminalView,
        reason: String,
    ) {
        val context = view.context
        val template = context.getString(R.string.terminal_start_failed)
        val lead = checkNotNull(TerminalNotice.lead(template)) { "'$template' ends with its reason" }
        val action = context.getString(R.string.terminal_start_failed_action)
        val drawn = lines(view)
        val right = (view.width - view.paddingRight).toFloat()
        val where = "$tag at ${view.width} px"
        drawn.forEach {
            Log.i(TAG, "$where: '${it.text}'")
            assertTrue("$where: '${it.text}' runs past $right", it.left + it.width <= right + EDGE_PX)
        }
        val all = bare(drawn.joinToString("") { it.text })
        assertTrue("$where: the tap line '$action' ends '$all'", all.endsWith(bare(action)))
        val words = all.removeSuffix(bare(action))
        assertTrue("$where: '$words' starts with '$lead'", words.startsWith(bare(lead)))
        val shown = words.removePrefix(bare(lead))
        when {
            reason.isEmpty() -> {
                assertEquals("$where: an empty reason draws nothing", "", shown)
            }

            shown == bare(reason) -> {
                assertTrue("$where: a whole reason fits 3 rows", drawn.size <= ROWS)
            }

            else -> {
                assertTrue("$where: a cut reason '$shown' ends with the ellipsis", shown.endsWith(ELLIPSIS))
                assertTrue("$where: '$shown' is the reason's start", bare(reason).startsWith(shown.dropLast(1)))
                assertTrue("$where: cut to 3 rows or to the ellipsis alone", drawn.size <= ROWS || shown == ELLIPSIS)
            }
        }
    }

    @Test
    fun aReasonOfTheSystemIsShownAndTheTapLineIsWhole() =
        NoticeViews.withoutShell {
            for (tag in NoticeViews.languages) {
                for (width in NoticeViews.widths()) {
                    val (view, session) = NoticeViews.open(NoticeViews.inLanguage(tag), width)
                    try {
                        val reason = checkNotNull(session.status.error) { "the shell started" }
                        check(tag, view, reason)
                    } finally {
                        NoticeViews.close(session)
                    }
                }
            }
        }

    @Test
    fun aLongReasonIsCutAndAnEmptyOneDrawsNothing() =
        NoticeViews.withoutShell {
            for (tag in NoticeViews.languages) {
                for (width in NoticeViews.widths()) {
                    for (reason in listOf(LONG_REASON, "")) {
                        val (view, session) = NoticeViews.open(NoticeViews.inLanguage(tag), width)
                        try {
                            NoticeViews.putStatus(session, TerminalStatus(error = reason))
                            check(tag, view, reason)
                            if (reason.isEmpty()) assertFalse(lines(view).any { ELLIPSIS in it.text })
                        } finally {
                            NoticeViews.close(session)
                        }
                    }
                }
            }
        }

    private companion object {
        const val TAG = "TerminalNoticeStartFailed"
        const val ROWS = 3
        const val ELLIPSIS = "…"
        const val EDGE_PX = 0.5f

        // A path and an OS error, longer than the notice holds at any width.
        const val LONG_REASON =
            "spawn /data/user/0/io.github.tasty_terminal.tasty/files/usr/bin/login: No such file or directory (os error 2)"
    }
}
