package dev.tasty.android.terminal

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.floor

/**
 * The notice covers whole rows of the terminal grid: in a view whose height is not a whole number
 * of rows, the top of the notice's first line is the edge between two grid rows, counted from the
 * top of the grid, and each further line sits one row lower.
 */
@RunWith(AndroidJUnit4::class)
class TerminalNoticePlacementTest {
    @Test
    fun theNoticeStartsOnARowEdgeOfTheGrid() =
        NoticeViews.withoutShell {
            for (tag in NoticeViews.languages) {
                val context = NoticeViews.inLanguage(tag)
                for (width in NoticeViews.widths()) {
                    val (probe, probeSession) = NoticeViews.open(context, width)
                    val rowHeight =
                        try {
                            NoticeViews
                                .draw(probe)
                                .texts
                                .first()
                                .rowHeight
                        } finally {
                            NoticeViews.close(probeSession)
                        }
                    // Half a row more than a whole number of rows: the grid leaves half a row under it.
                    val height = (GRID_ROWS * rowHeight + rowHeight / 2).toInt()
                    val (view, session) = NoticeViews.open(context, width, height)
                    try {
                        // With no shell, the notice is all the view draws.
                        val lines = NoticeViews.draw(view).texts
                        val rows = floor((height - view.paddingTop - view.paddingBottom) / rowHeight).toInt()
                        assertEquals(GRID_ROWS, rows)
                        val top = view.paddingTop + (rows - lines.size) * rowHeight
                        lines.forEachIndexed { i, line ->
                            Log.i(TAG, "$tag $width x $height: line $i '${line.text}' row top ${line.rowTop}")
                            val expected = top + i * rowHeight
                            assertTrue(
                                "$tag at $width x $height px: line $i starts at ${line.rowTop}, not at $expected",
                                abs(line.rowTop - expected) <= EDGE_PX,
                            )
                        }
                    } finally {
                        NoticeViews.close(session)
                    }
                }
            }
        }

    private companion object {
        const val TAG = "TerminalNoticePlacement"
        const val GRID_ROWS = 8

        // Text positions are in fractions of a pixel; half a pixel off is rounding.
        const val EDGE_PX = 0.5f
    }
}
