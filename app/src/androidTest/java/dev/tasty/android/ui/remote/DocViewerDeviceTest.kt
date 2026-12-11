package dev.tasty.android.ui.remote

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.viewer.AppDocRenderer
import dev.tasty.android.remote.viewer.DocBench
import dev.tasty.android.remote.viewer.DocBench.Companion.settle
import dev.tasty.android.remote.viewer.DocKind
import dev.tasty.android.remote.viewer.DocPage
import dev.tasty.android.remote.viewer.DocRendering
import dev.tasty.android.remote.viewer.Lookout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The connection hints of a document (preconnect, dns-prefetch, preload, prefetch, modulepreload,
 * prerender) against the place that stands for the outside network ([Lookout]): the page as the
 * remote gives it opens connections there on the Android that does so, and the page the app's
 * renderer makes of it opens none. HTML and SVG, whose XHTML `link` the WebView follows too.
 */
@RunWith(AndroidJUnit4::class)
class DocViewerDeviceTest {
    private val renderer = AppDocRenderer("Image did not load") { error("no diagrams here") }

    /** The connections [page] opens to [lookout] once it asked for its last resource and settled. */
    private fun connections(
        bench: DocBench,
        lookout: Lookout,
        page: DocPage,
    ): Int {
        val before = lookout.connections
        bench.showAndWait(page)
        settle()
        return lookout.connections - before
    }

    private fun compare(
        format: FileFormat,
        kind: DocKind,
        text: (Lookout) -> String,
    ) {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                val raw = text(lookout)
                val path = "$FOLDER/hints.${format.extensions.first()}"
                val given = connections(bench, lookout, DocPage(kind, path, raw))
                val rendering = renderer.render(format, path, raw.toByteArray())
                val drawn = (rendering as DocRendering.Drawn).drawn
                val made = connections(bench, lookout, drawn.page)
                bench.say("hints", "format" to format, "given" to given, "made" to made)
                // The Android this was measured on opens them (API 37: 4 for the HTML page).
                if (Build.VERSION.SDK_INT >= OPENS_HINTS) assertTrue("$format given: $given", given > 0)
                assertEquals("$format made", 0, made)
            }
        }
    }

    @Test
    fun theHintsOfAnHtmlDocumentOpenNoConnectionOnceRendered() =
        compare(FileFormat.Html, DocKind.Html) { lookout ->
            val at = "https://127.0.0.1:${lookout.tcpPort}"
            """
            |<!doctype html>
            |<html><head>
            |<link rel="preconnect" href="$at/preconnect">
            |<link rel="dns-prefetch" href="$at/dns-prefetch">
            |<link rel="preload" href="$at/preload.png" as="image">
            |<link rel="prefetch" href="$at/prefetch">
            |<link rel="modulepreload" href="$at/module.js">
            |<link rel="prerender" href="$at/prerender">
            |</head><body><p>Hints</p><img src="${DocBench.DONE}" alt=""></body></html>
            """.trimMargin()
        }

    @Test
    fun theHintsOfAnSvgDocumentOpenNoConnectionOnceRendered() =
        compare(FileFormat.Svg, DocKind.Svg) { lookout ->
            val at = "https://127.0.0.1:${lookout.tcpPort}"
            """
            |<svg xmlns="http://www.w3.org/2000/svg" xmlns:xhtml="http://www.w3.org/1999/xhtml"
            |  width="200" height="100" viewBox="0 0 200 100">
            |<xhtml:link rel="preconnect" href="$at/svg-preconnect"/>
            |<foreignObject width="200" height="50">
            |<div xmlns="http://www.w3.org/1999/xhtml"><link rel="preconnect" href="$at/foreign-preconnect"/></div>
            |</foreignObject>
            |<rect width="200" height="50" fill="#89b4fa"/>
            |<image href="${DocBench.DONE}" x="0" y="50" width="10" height="10"/>
            |</svg>
            """.trimMargin()
        }

    private companion object {
        const val FOLDER = "/home/dev/work"
        const val OPENS_HINTS = 37
    }
}
