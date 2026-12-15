package dev.tasty.android.remote.viewer

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.remote.viewer.Attempts.assertHeard
import dev.tasty.android.remote.viewer.Attempts.page
import dev.tasty.android.remote.viewer.Attempts.withPlain
import dev.tasty.android.remote.viewer.DocBench.Companion.settle
import dev.tasty.android.remote.viewer.DocBench.Companion.waitFor
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/**
 * What a page gets from its folder is an image, a style or a font of the type the app set, and
 * never a document; no script of an SVG runs; local schemes give nothing; the page has no native
 * object to call; and a resource the app fails to read is only that resource missing.
 */
@RunWith(AndroidJUnit4::class)
class DocFrameContentTest {
    private fun text(text: String): DocReply = DocReply.Body(ByteArrayInputStream(text.toByteArray()))

    @Test
    fun onlyImagesStylesAndFontsAreAnsweredAndNoneBecomesADocument() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                val svg = lookout.fill(DocBench.asset("svg-image.svg"))

                // Each use of the SVG gets its own copy, whose insides are named after the use.
                fun svgFor(name: String): String {
                    val use = SVG_USES.entries.single { name.endsWith("/${it.key}") }.value
                    return svg.replace("svg-image-", "svg-$use-")
                }
                bench.reply = { resource ->
                    when {
                        resource.path.endsWith(
                            "/looks-like.png",
                        ) -> text(".from-png { background-image: url(\"css-from-png.png\"); }")

                        resource.path.endsWith(
                            "/real.css",
                        ) -> text(".from-css { background-image: url(\"css-ok.png\"); }")

                        resource.path.endsWith(".svg") -> text(svgFor(resource.path))

                        else -> DocBench.smallFile(resource)
                    }
                }
                val connections = lookout.connections
                val generation = bench.showAndWait(page(DocKind.Html, "types.html", lookout))
                settle()
                for (request in bench.requests(generation)) {
                    bench.say(
                        "types",
                        "route" to request.route,
                        "url" to request.url,
                        "accept" to request.headers["Accept"],
                        "dest" to request.headers["Sec-Fetch-Dest"],
                    )
                }
                assertEquals(0, lookout.connections - connections)
                for (name in listOf("script.js", "page.html", "readme.md", "types.html", "data.json")) {
                    assertEquals(name, 0, bench.asked(generation, name))
                }
                // The documents and the script were asked for and refused for their type.
                val refused =
                    bench.requests(generation).filter { it.route == DocRoute.Refused(Refusal.Type) }.map { it.url }
                for (name in listOf("script.js", "page.html", "readme.md", "data.json")) {
                    assertTrue("$name $refused", refused.any { it.endsWith("/$name") })
                }
                // A style given as an image is not used; one given as a style is.
                assertTrue(bench.asked(generation, "css-ok.png") >= 1)
                assertEquals(0, bench.asked(generation, "css-from-png.png"))
                // A TIFF is asked for, to be answered as PNG.
                val tiff =
                    bench.resources.map { it.value }.filter {
                        it.generation == generation &&
                            it.path.endsWith("/scan.tiff")
                    }
                assertEquals(tiff.toString(), 1, tiff.size)
                assertTrue(tiff.single().type.toPng)
                // The SVG came for the image only, never for a frame, an object or an embed, and as
                // an image it loaded nothing more.
                assertEquals(1, bench.asked(generation, "pic-image.svg"))
                for (name in listOf("pic-frame.svg", "pic-object.svg", "pic-embed.svg")) {
                    assertEquals(name, 0, bench.asked(generation, name))
                }
                for (use in SVG_USES.values) {
                    for (inside in SVG_INSIDE) {
                        val name = "svg-$use-$inside"
                        assertEquals(name, 0, bench.asked(generation, name))
                    }
                }
                // In a plain WebView each use asks for its SVG; as a frame, an object and an embed it
                // opens as a document, whose script runs and whose resource loads, each under the
                // name of its use. As an image it runs nothing.
                for (name in SVG_USES.keys) lookout.serve("/$name", "image/svg+xml", svgFor("/$name"))
                val from = lookout.heard.size
                val documents = SVG_USES.values.filter { it != "image" }
                val insides = documents.flatMap { listOf("/svg-$it-script.png", "/svg-$it-resource.png") }
                val expected = SVG_USES.keys.map { "/$it" } + insides
                withPlain(bench, lookout, "types.html") {
                    assertHeard(bench, lookout, "types", from, expected)
                }
                val heard = lookout.heard.drop(from)
                assertEquals(heard.toString(), 0, heard.count { it.path == "/svg-image-script.png" })
            }
        }
    }

    @Test
    fun anSvgDocumentRunsNoScriptAndHandsItsLinkOver() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                val connections = lookout.connections
                val page = page(DocKind.Svg, "svg-doc.svg", lookout)
                val generation = bench.showAndWait(page)
                settle(Attempts.TAP_DELAY_MS)
                bench.tap()
                assertTrue(waitFor { bench.links.isNotEmpty() })
                settle()
                for (request in bench.requests(generation)) {
                    bench.say(
                        "svg-doc",
                        "route" to request.route,
                        "url" to request.url,
                    )
                }
                assertEquals(0, lookout.connections - connections)
                assertEquals(1, bench.asked(generation, "svg-doc-allowed.png"))
                assertEquals(0, bench.asked(generation, "svg-doc-script.png"))
                assertEquals(0, bench.asked(generation, "svg-doc-onload.png"))
                assertEquals(listOf(lookout.url("/svg-doc-link")), bench.links.toList())
                assertEquals(emptyList<DocEvent.Request>(), Attempts.otherNavigations(bench))
                // The same SVG as a page of its own in a plain WebView runs its scripts.
                val address = "https://plain.tasty.invalid/svg-doc.svg"
                val plain = bench.onMain { PlainFrame(it, mapOf(address to ("image/svg+xml" to page.text))) }
                try {
                    bench.swapIn(plain.view)
                    bench.onMain { plain.view.loadUrl(address) }
                    assertTrue(waitFor { plain.requests.any { it.endsWith("/svg-doc-script.png") } })
                } finally {
                    bench.onMain { plain.view.destroy() }
                }
            }
        }
    }

    @Test
    fun localSchemesGiveNothing() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                val values = mapOf("CONTENT" to BenchProvider.CONTENT)
                val generation = bench.showAndWait(page(DocKind.Diagram, "local.html", lookout, values = values))
                settle()
                val results = Attempts.results(bench)
                bench.say("local", "results" to results)
                for (request in bench.requests(generation)) {
                    bench.say(
                        "local",
                        "route" to request.route,
                        "url" to request.url,
                    )
                }
                // Nothing loads, whether it is there or not.
                assertEquals("", results.getString("style"))
                for (name in LOCAL_THERE + LOCAL_MISSING) assertEquals(name, "error", results.getString(name))
                assertTrue(results.getString("fetchFile").startsWith("rejected:"))
                assertTrue(results.getString("fetchContent").startsWith("rejected:"))
                // A plain WebView allowed files and content loads what is there, and not what is
                // missing: the frame's errors above are refusals, not files that are not there.
                val plain =
                    bench.onMain {
                        PlainFrame(it).also { frame ->
                            frame.view.settings.allowFileAccess = true
                            frame.view.settings.allowContentAccess = true
                        }
                    }
                try {
                    bench.swapIn(plain.view)
                    bench.onMain {
                        plain.load("file:///android_asset/", Attempts.plain("local.html", lookout, values))
                    }
                    assertTrue(waitFor { plain.finished.isNotEmpty() })
                    assertTrue(waitFor { Attempts.results(bench, plain.view).has("style") })
                    val plainResults = Attempts.results(bench, plain.view)
                    bench.say("local-plain", "results" to plainResults)
                    assertEquals("1", plainResults.getString("style"))
                    for (name in LOCAL_THERE) assertEquals(name, "loaded", plainResults.getString(name))
                    for (name in LOCAL_MISSING) assertEquals(name, "error", plainResults.getString(name))
                } finally {
                    bench.onMain { plain.view.destroy() }
                }
            }
        }
    }

    @Test
    fun aPageHasNoNativeObjectToCall() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                bench.showAndWait(page(DocKind.Diagram, "bridge.html", lookout))
                val frame = names(Attempts.results(bench).getJSONArray("names"))
                val plain = plainNames(bench, lookout, bridge = false)
                val bridged = plainNames(bench, lookout, bridge = true)
                bench.say(
                    "bridge",
                    "frameOnly" to (frame - plain),
                    "plainOnly" to (plain - frame),
                    "bridgedOnly" to (bridged - plain),
                )
                // The comparison sees a native object when there is one.
                assertEquals(setOf(BRIDGE), bridged - plain)
                assertEquals(emptySet<String>(), frame - plain)
            }
        }
    }

    @Test
    fun aResourceTheAppFailsToReadIsOnlyThatResourceMissing() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                bench.reply = { resource ->
                    when (resource.path.substringAfterLast('/')) {
                        "throws-io.png" -> throw IOException("the remote went away")
                        "throws.png" -> throw SharedCodeError("an error of the shared code")
                        "stream-io.png" -> DocReply.Body(Breaking(IOException("the remote went away")))
                        "stream-throws.png" -> DocReply.Body(Breaking(SharedCodeError("an error of the shared code")))
                        else -> DocBench.smallFile(resource)
                    }
                }
                val generation = bench.showAndWait(page(DocKind.Diagram, "failures.html", lookout))
                settle()
                val results = Attempts.results(bench)
                bench.say("failures", "results" to results)
                assertEquals("loaded", results.getString("fine"))
                for (name in listOf("throws-io", "throws", "stream-io", "stream-throws")) {
                    assertEquals(name, "error", results.getString(name))
                    assertEquals(name, 1, bench.asked(generation, "$name.png"))
                }
                // The page and the frame go on: another page still shows.
                bench.showAndWait(page(DocKind.Html, "history-a.html", lookout))
            }
        }
    }

    /** An error as the shared code's bindings raise it: a checked exception, not a runtime one. */
    private class SharedCodeError(
        message: String,
    ) : Exception(message)

    /** A stream that gives the start of a PNG and then fails with [failure]. */
    private class Breaking(
        private val failure: Exception,
    ) : InputStream() {
        private val start = DocBench.PNG.copyOf(PNG_START)
        private var at = 0

        override fun read(): Int {
            if (at < start.size) return start[at++].toInt() and BYTE_MASK
            throw failure
        }
    }

    private fun names(array: JSONArray): Set<String> = (0 until array.length()).map { array.getString(it) }.toSet()

    private fun plainNames(
        bench: DocBench,
        lookout: Lookout,
        bridge: Boolean,
    ): Set<String> {
        val plain = bench.onMain { PlainFrame(it) }
        try {
            bench.swapIn(plain.view)
            bench.onMain {
                if (bridge) plain.view.addJavascriptInterface(Any(), BRIDGE)
                plain.load("https://plain.tasty.invalid/", Attempts.plain("bridge.html", lookout))
            }
            assertTrue(waitFor { plain.finished.isNotEmpty() })
            return names(Attempts.results(bench, plain.view).getJSONArray("names"))
        } finally {
            bench.onMain { plain.view.destroy() }
        }
    }

    private companion object {
        const val BRIDGE = "benchBridge"
        const val PNG_START = 16
        const val BYTE_MASK = 0xFF

        /** The SVGs of `types.html` by the use the page makes of each. */
        val SVG_USES =
            mapOf(
                "pic-frame.svg" to "frame",
                "pic-object.svg" to "object",
                "pic-embed.svg" to "embed",
                "pic-image.svg" to "image",
            )

        /** What an SVG holds, which loads only when the SVG opens as a document: `svg-<use>-` and these. */
        val SVG_INSIDE = listOf("resource.png", "script.png", "onload.png", "import.css", "fill.png")

        /** The local images of `local.html` that are there. */
        val LOCAL_THERE = listOf("resImage", "contentImage")

        /** The local images of `local.html` that are not there. */
        val LOCAL_MISSING = listOf("missingAsset", "missingRes", "missingContent")
    }
}
