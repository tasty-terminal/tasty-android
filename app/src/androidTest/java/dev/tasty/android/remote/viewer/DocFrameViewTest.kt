package dev.tasty.android.remote.viewer

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.remote.viewer.DocBench.Companion.settle
import dev.tasty.android.remote.viewer.DocBench.Companion.waitFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * How the frame sets its view for each kind of page, and how it moves a page shown to one of its
 * elements: inside the page, with no request.
 */
@RunWith(AndroidJUnit4::class)
class DocFrameViewTest {
    private val folder = Attempts.FOLDER

    private fun page(kind: DocKind): DocPage {
        val name = if (kind == DocKind.Svg) "v.svg" else "v.html"
        val text =
            if (kind == DocKind.Svg) {
                "<svg xmlns=\"http://www.w3.org/2000/svg\"><image href=\"done.png\" width=\"1\" height=\"1\"/></svg>"
            } else {
                "<!doctype html><html><body><p>view</p><img src=\"done.png\"></body></html>"
            }
        return DocPage(kind, "$folder/$name", text)
    }

    @Test
    fun aMarkdownPageFollowsTheFontSizeAndDoesNotZoom() =
        DocBench().use { bench ->
            bench.showAndWait(page(DocKind.Markdown))
            bench.onMain { activity ->
                val settings = bench.frame.view.settings
                val scale = activity.resources.configuration.fontScale
                assertFalse(settings.supportZoom())
                assertFalse(settings.builtInZoomControls)
                assertFalse(settings.useWideViewPort)
                assertEquals(Math.round(scale * 100), settings.textZoom)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    assertFalse(settings.isAlgorithmicDarkeningAllowed)
                }
            }
        }

    @Test
    fun anHtmlOrSvgPageZoomsAndKeepsItsTextSize() {
        for (kind in listOf(DocKind.Html, DocKind.Svg)) {
            DocBench().use { bench ->
                bench.showAndWait(page(kind))
                bench.onMain {
                    val settings = bench.frame.view.settings
                    assertTrue("$kind", settings.supportZoom())
                    assertTrue("$kind", settings.builtInZoomControls)
                    assertFalse("$kind", settings.displayZoomControls)
                    assertTrue("$kind", settings.useWideViewPort)
                    assertEquals("$kind", 100, settings.textZoom)
                }
            }
        }
    }

    /** The ground in the lower right corner of the view, where the page of [page] has nothing. */
    private fun DocBench.ground(): Int {
        val place = IntArray(2)
        val (right, bottom) =
            onMain {
                frame.view.getLocationOnScreen(place)
                place[0] + frame.view.width to place[1] + frame.view.height
            }
        val shot = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        return shot.copy(Bitmap.Config.ARGB_8888, false).getPixel(right - CORNER_PX, bottom - CORNER_PX)
    }

    @Test
    fun theGroundOfAMarkdownPageFollowsTheFocusAndAnHtmlPageKeepsItsOwn() =
        DocBench().use { bench ->
            val style = "<link rel=\"stylesheet\" href=\"/a/doc.css\">"
            val text = "<!doctype html><html><head>$style</head><body><p>view</p><img src=\"done.png\"></body></html>"
            val generation = bench.showAndWait(DocPage(DocKind.Markdown, "$folder/v.html", text))
            assertTrue("focused", waitFor { bench.ground() == FOCUSED })
            bench.onMain { bench.frame.focused = false }
            assertTrue("unfocused", waitFor { bench.ground() == UNFOCUSED })
            assertEquals(1, bench.requests(generation).count { it.route == DocRoute.Document })
            bench.showAndWait(page(DocKind.Html))
            assertTrue("an HTML page", waitFor { bench.ground() == Color.WHITE })
            bench.onMain { bench.frame.focused = true }
            settle()
            assertEquals(Color.WHITE, bench.ground())
        }

    @Test
    fun goingToAnElementStaysInThePage() =
        DocBench().use { bench ->
            val filler = (1..FILLER).joinToString("") { "<p>line $it</p>" }
            val text =
                "<!doctype html><html><body><h1 id=\"top\">Top</h1>$filler<h2 id=\"far\">Far</h2>$filler" +
                    "<h2 id=\"제목 1\">Korean</h2>$filler<img src=\"done.png\"></body></html>"
            val generation = bench.showAndWait(DocPage(DocKind.Markdown, "$folder/g.html", text))
            settle()
            val started = bench.seen<DocEvent.PageStarted>().size

            fun scrollY() = bench.onMain { bench.frame.view.scrollY }

            fun log(step: String) =
                bench.say(
                    "go-to",
                    "step" to step,
                    "scrollY" to scrollY(),
                    "url" to bench.shownUrl(),
                    "history" to bench.historySize(),
                )
            log("shown")
            bench.onMain { bench.frame.goTo("far") }
            assertTrue(waitFor { scrollY() > 0 })
            val far = scrollY()
            log("far")
            bench.onMain { bench.frame.goTo("제목 1") }
            assertTrue(waitFor { scrollY() > far })
            log("korean")
            bench.onMain { bench.frame.goTo(null) }
            assertTrue(waitFor { scrollY() == 0 })
            log("top")
            // The same place again moves there again, and loads nothing.
            for (round in 1..2) {
                // A move in the same moment as the one to the top can be lost; a tap never comes that soon.
                settle(BETWEEN_TAPS_MS)
                bench.onMain { bench.frame.goTo("제목 1") }
                assertTrue(waitFor { scrollY() > far })
                log("again $round")
                bench.onMain { bench.frame.goTo(null) }
                assertTrue(waitFor { scrollY() == 0 })
            }
            bench.onMain { bench.frame.goTo("missing") }
            settle()
            log("missing")
            val documents = bench.requests(generation).count { it.route == DocRoute.Document }
            assertEquals(1, documents)
            assertEquals(started, bench.seen<DocEvent.PageStarted>().size)
            assertEquals(emptyList<DocEvent.Request>(), Attempts.otherNavigations(bench))
        }

    private companion object {
        const val FILLER = 120
        const val BETWEEN_TAPS_MS = 300L
        const val CORNER_PX = 60
        const val FOCUSED = 0xFF000000.toInt()
        const val UNFOCUSED = 0xFF1E1E2E.toInt()
    }
}
