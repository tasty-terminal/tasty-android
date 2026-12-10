package dev.tasty.android.terminal

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.terminal.NoticeViews.bare
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The notice of a shell that exited is read to its end in every language, in a view as narrow as
 * half of a 320 dp phone and at the device's whole width: no text the view draws runs past its
 * right edge, and the notice's words are all drawn.
 */
@RunWith(AndroidJUnit4::class)
class TerminalNoticeExitedTest {
    @Test
    fun theExitedNoticeFitsTheViewInEachLanguage() {
        for (tag in NoticeViews.languages) {
            val context = NoticeViews.inLanguage(tag)
            val words = context.getString(R.string.terminal_exited)
            for (width in NoticeViews.widths()) {
                val (view, session) = NoticeViews.open(context, width)
                try {
                    NoticeViews.exit(view, session)
                    val drawn = NoticeViews.draw(view).texts
                    val right = (view.width - view.paddingRight).toFloat()
                    for (text in drawn) {
                        Log.i(TAG, "$tag $width: '${text.text}' ${text.left}+${text.width} of $right")
                        assertTrue(
                            "$tag at $width px: '${text.text}' ends at ${text.left + text.width} past $right",
                            text.left + text.width <= right + EDGE_PX,
                        )
                    }
                    val all = bare(drawn.joinToString("") { it.text })
                    assertTrue("$tag at $width px: '$words' is drawn whole in '$all'", bare(words) in all)
                } finally {
                    NoticeViews.close(session)
                }
            }
        }
    }

    private companion object {
        const val TAG = "TerminalNoticeExited"

        // Text measures in fractions of a pixel; half a pixel past the edge is rounding.
        const val EDGE_PX = 0.5f
    }
}
