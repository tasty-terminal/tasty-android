package dev.tasty.android.remote.viewer

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * How the frame sets its view for each kind of page.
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
}
