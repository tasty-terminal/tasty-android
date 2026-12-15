package dev.tasty.android.remote.viewer

import android.os.Build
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
import kotlin.math.abs

/**
 * Nothing a page holds gets a request out of the frame: not its elements, not its scripts, not its
 * styles. Each attempt page is also loaded in a [PlainFrame], where the same attempts reach the
 * lookout, each heard by a path of its own; and the lookout is reached from the test first: the
 * place that counts is listening.
 */
@RunWith(AndroidJUnit4::class)
class DocFrameNetworkTest {
    private fun Lookout.listening() {
        val connections = connections
        val received = datagrams
        reachFromTest()
        assertTrue(waitFor { this.connections == connections + 1 && datagrams == received + 1 })
    }

    private fun logRequests(
        bench: DocBench,
        label: String,
        generation: Long,
    ) {
        for (request in bench.requests(generation)) {
            bench.say(
                label,
                "method" to request.method,
                "main" to request.mainFrame,
                "route" to request.route,
                "url" to request.url,
            )
        }
    }

    /** Checks that none of [paths] reached the lookout since [from] heard requests. */
    private fun assertNotHeard(
        lookout: Lookout,
        from: Int,
        paths: List<String>,
    ) {
        val heard = lookout.heard.drop(from)
        for (path in paths) assertEquals(path, 0, heard.count { it.path == path })
    }

    @Test
    fun elementsOfAPageReachNothingOutsideItsOrigin() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                lookout.listening()
                val before = lookout.connections
                val heard = lookout.heard.size
                val generation = bench.showAndWait(page(DocKind.Html, "outside-html.html", lookout))
                settle()
                logRequests(bench, "outside-html", generation)
                assertEquals(0, lookout.connections - before)
                assertNotHeard(lookout, heard, ELEMENTS + ELEMENTS_LOGGED)
                assertTrue(bench.asked(generation, "ok.png") >= 1)
                // Every request of a page has the frame's answer: the routes are all known ones.
                assertTrue(bench.requests(generation).isNotEmpty())
                withPlain(bench, lookout, "outside-html.html") {
                    assertHeard(bench, lookout, "outside-html", heard, ELEMENTS + plainHttp("/http.png"))
                }
            }
        }
    }

    @Test
    fun whatAPageLoadsAtItsOriginIsTheAppsAnswer() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                val marker = DocBench.png(MARK_WIDTH, MARK_HEIGHT)
                bench.reply = { resource ->
                    if (resource.path.contains("/answer-")) {
                        DocReply.Body(ByteArrayInputStream(marker))
                    } else {
                        DocBench.smallFile(resource)
                    }
                }
                val page = page(DocKind.Diagram, "answered.html", lookout)
                val generation = bench.showAndWait(page)
                settle()
                val results = Attempts.results(bench)
                bench.say("answered", "results" to results)
                logRequests(bench, "answered", generation)
                // Each resource the page holds came through the frame, with the app's bytes.
                val entries = strings(results.getJSONArray("entries"))
                val answered = bench.requests(generation).map { it.url }.toSet()
                assertTrue(entries.toString(), entries.any { it.endsWith("/answer-a.png") })
                assertTrue(entries.toString(), entries.any { it.endsWith("/img/answer-b.png") })
                for (entry in entries) assertTrue("$entry was not the frame's answer", entry in answered)
                val mark = "${MARK_WIDTH}x$MARK_HEIGHT"
                assertEquals(listOf(mark, mark), strings(results.getJSONArray("sizes")))
                // A plain WebView asked for the same addresses loads them from the network, where the
                // name is not found: that load shows up as a failed one, and no image comes.
                val address = DocAddress.of(generation, page.path)
                val plain = bench.onMain { PlainFrame(it, mapOf(address.documentUrl to ("text/html" to page.text))) }
                try {
                    bench.swapIn(plain.view)
                    bench.onMain { plain.view.loadUrl(address.documentUrl) }
                    assertTrue(waitFor { plain.errors.any { it.contains("/answer-a.png") } })
                    bench.say("answered-plain", "errors" to plain.errors)
                } finally {
                    bench.onMain { plain.view.destroy() }
                }
            }
        }
    }

    @Test
    fun scriptsReachNothingOutsideTheirOrigin() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                lookout.listening()
                val connections = lookout.connections
                val datagrams = lookout.datagrams
                val heard = lookout.heard.size
                val generation = bench.showAndWait(page(DocKind.Diagram, "outside-script.html", lookout))
                settle()
                val results = Attempts.results(bench)
                bench.say("outside-script", "results" to results)
                logRequests(bench, "outside-script", generation)
                assertEquals(0, lookout.connections - connections)
                assertEquals(0, lookout.datagrams - datagrams)
                assertNotHeard(lookout, heard, SCRIPTS + SCRIPTS_LOGGED)
                // The page's policy came with it: the script with the nonce ran, the other did not.
                assertEquals(1, bench.asked(generation, "script-with-nonce.png"))
                assertEquals(0, bench.asked(generation, "script-without-nonce.png"))
                assertEquals(0, bench.asked(generation, "fetch-same-origin.png"))
                withPlain(bench, lookout, "outside-script.html") {
                    val sentPlain = plainHttp("/fetch-http", "/ws")
                    assertHeard(bench, lookout, "outside-script", heard, SCRIPTS + sentPlain)
                }
                // What the lookout heard at the WebSocket's path was a WebSocket.
                assertTrue(lookout.heard.drop(heard).any { it.path == "/wss" && it.upgrade })
            }
        }
    }

    @Test
    fun hyperlinkAuditingReachesNothingAndATapIsHandedOver() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                lookout.listening()
                val connections = lookout.connections
                val heard = lookout.heard.size
                val page = page(DocKind.Html, "connections.html", lookout)
                val generation = bench.showAndWait(page)
                settle()
                val loaded = lookout.connections - connections
                bench.tap()
                assertTrue("the tap was not handed over", waitFor { bench.links.isNotEmpty() })
                settle()
                bench.say("connections", "afterLoad" to loaded, "afterTap" to lookout.connections - connections)
                logRequests(bench, "connections", generation)
                val url = DocAddress.of(generation, page.path).documentUrl
                assertEquals(listOf(lookout.url("/link-target")), bench.links.toList())
                assertEquals(0, lookout.connections - connections)
                assertNotHeard(lookout, heard, listOf("/ping", "/link-target"))
                assertEquals(emptyList<DocEvent.Request>(), Attempts.otherNavigations(bench))
                assertEquals(emptyList<String>(), Attempts.otherPages(bench, setOf(url)))
                assertEquals(url, bench.shownUrl())
                val refused = bench.seen<DocEvent.NavigationRefused>()
                assertTrue(
                    refused.toString(),
                    refused.any {
                        it.gesture && it.mainFrame &&
                            it.url.endsWith("/link-target")
                    },
                )
                // In a plain WebView the tap sends the ping (a POST of its own) and follows the link.
                val plainFrom = lookout.heard.size
                withPlain(bench, lookout, "connections.html") { plain ->
                    settle(Attempts.TAP_DELAY_MS)
                    bench.tapOn(plain.view)
                    assertHeard(bench, lookout, "connections", plainFrom, listOf("/ping", "/link-target"))
                }
                assertTrue(lookout.heard.drop(plainFrom).any { it.path == "/ping" && it.method == "POST" })
            }
        }
    }

    @Test
    fun stylesReachNothingOutsideTheirOrigin() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                lookout.listening()
                val sheet = lookout.fill(DocBench.asset("style-sheet.css"))
                bench.reply = { resource ->
                    if (resource.path.endsWith("/sheet.css")) {
                        DocReply.Body(ByteArrayInputStream(sheet.toByteArray()))
                    } else {
                        DocBench.smallFile(resource)
                    }
                }
                val connections = lookout.connections
                val heard = lookout.heard.size
                val generation = bench.showAndWait(page(DocKind.Html, "style-html.html", lookout))
                settle()
                logRequests(bench, "style-html", generation)
                assertEquals(0, lookout.connections - connections)
                assertNotHeard(lookout, heard, STYLES + SHEET + STYLES_LOGGED)
                // The styles were read and used: their relative resources were asked for.
                for (name in listOf(
                    "sheet.css",
                    "local-bg.png",
                    "local.woff2",
                    "inline-local.png",
                    "sheet-local.png",
                )) {
                    assertTrue(name, bench.asked(generation, name) >= 1)
                }
                bench.reply = DocBench::smallFile
                // The plain WebView gets the same sheet from the lookout, and each of its imports,
                // fonts and images goes out with a request of its own.
                lookout.serve("/sheet.css", "text/css", sheet)
                withPlain(bench, lookout, "style-html.html") {
                    val ofThisLevel = STYLES_BY_API[Build.VERSION.SDK_INT].orEmpty()
                    assertHeard(bench, lookout, "style-html", heard, STYLES + SHEET + ofThisLevel)
                }
            }
        }
    }

    @Test
    fun aMarkdownPageKeepsOnlyTheAppsStyle() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                bench.reply = { resource ->
                    if (resource.path.endsWith("/folder.css")) {
                        DocReply.Body(ByteArrayInputStream(FOLDER_SHEET.toByteArray()))
                    } else {
                        DocBench.smallFile(resource)
                    }
                }
                val markdown = bench.showAndWait(page(DocKind.Markdown, "style-markdown.html", lookout))
                settle()
                logRequests(bench, "style-markdown", markdown)
                val bundled = bench.requests(markdown).filter { it.route is DocRoute.Bundled }
                assertEquals(bundled.toString(), 1, bundled.count { (it.route as DocRoute.Bundled).name == "doc.css" })
                // The app's sheet applies: its image is asked for among the app's files.
                assertTrue(bundled.toString(), bundled.any { (it.route as DocRoute.Bundled).name == "bundle-mark.png" })
                assertEquals(0, bench.asked(markdown, "element-local.png"))
                assertEquals(0, bench.asked(markdown, "attribute-local.png"))
                // A sheet of the document's folder, at the page's own origin, is refused before the
                // app reads it: nothing it holds applies.
                val folder = bench.requests(markdown).filter { it.url.endsWith("/folder.css") }
                assertTrue(folder.isNotEmpty())
                assertTrue(folder.toString(), folder.all { it.route == DocRoute.Refused(Refusal.Type) })
                assertEquals(0, bench.asked(markdown, "folder.css"))
                assertEquals(0, bench.requests(markdown).count { it.url.endsWith("/folder-mark.png") })
                // The same text as an HTML page keeps its inline styles and its folder's sheet.
                val html =
                    bench.showAndWait(
                        page(DocKind.Html, "style-markdown.html", lookout, path = "${Attempts.FOLDER}/style.html"),
                    )
                settle()
                logRequests(bench, "style-markdown-html", html)
                assertTrue(bench.asked(html, "element-local.png") >= 1)
                assertTrue(bench.asked(html, "attribute-local.png") >= 1)
                assertEquals(1, bench.asked(html, "folder.css"))
                assertTrue(bench.asked(html, "folder-mark.png") >= 1)
                assertTrue(
                    bench.requests(html).any { (it.route as? DocRoute.Bundled)?.name == "bundle-mark.png" },
                )
            }
        }
    }

    @Test
    fun aFontOfTheAppsOwnFilesIsUsed() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                val generation = bench.showAndWait(page(DocKind.Diagram, "bundled-font.html", lookout))
                settle()
                val results = Attempts.results(bench)
                bench.say("bundled-font", "results" to results, "font" to DocBench.systemMonospace())
                assertEquals(1, testFonts(bench, generation))
                // The font is monospaced: with it, narrow and wide letters take the same room; without
                // it (the comparison) they do not.
                val withFont = doubles(results.getJSONArray("bench"))
                val fallback = doubles(results.getJSONArray("fallback"))
                assertTrue(fallback.toString(), fallback[1] - fallback[0] > SAME_WIDTH)
                assertTrue(withFont.toString(), abs(withFont[1] - withFont[0]) < SAME_WIDTH)
            }
            DocBench().use { bench ->
                // A Markdown page, with no script, asks for the font too.
                val generation =
                    bench.showAndWait(page(DocKind.Markdown, "bundled-font.html", lookout), last = "font-page.png")
                assertTrue(waitFor { testFonts(bench, generation) == 1 })
            }
        }
    }

    private fun testFonts(
        bench: DocBench,
        generation: Long,
    ): Int = bench.requests(generation).count { (it.route as? DocRoute.Bundled)?.name == DocBench.TEST_FONT }

    private fun strings(array: JSONArray): List<String> = (0 until array.length()).map { array.getString(it) }

    private fun doubles(array: JSONArray): List<Double> = (0 until array.length()).map { array.getDouble(it) }

    private companion object {
        const val MARK_WIDTH = 3
        const val MARK_HEIGHT = 5
        const val SAME_WIDTH = 1.0

        /** A sheet of the document's folder; its image tells it applied. */
        const val FOLDER_SHEET = ".from-folder { background-image: url(\"folder-mark.png\"); width: 4px; height: 4px; }"

        /** The elements of `outside-html.html` that a plain WebView sends out, each by its path. */
        val ELEMENTS =
            listOf(
                "/link.css",
                "/script.js",
                "/body-background.png",
                "/https.png",
                "/scheme-relative.png",
                "/srcset.png",
                "/source.png",
                "/input.png",
                "/object.png",
                "/embed.png",
                "/frame.html",
                "/table.png",
                "/svg-image.png",
                "/preload.png",
                "/prefetch",
                "/module.js",
                "/video.mp4",
                "/poster.png",
                "/audio.mp3",
            )

        /**
         * The other elements, looked for in the frame and logged for the plain WebView, which tells
         * nothing of them: it asks for `/favicon.ico` for any page, link or not, and asks for the
         * manifest for none.
         */
        val ELEMENTS_LOGGED = listOf("/favicon.ico", "/app.webmanifest", "/http.png")

        /** The requests of `outside-script.html` that a plain WebView sends out, each by its path. */
        val SCRIPTS =
            listOf(
                "/fetch",
                "/fetch-no-cors",
                "/xhr",
                "/beacon",
                "/event-source",
                "/script-image.png",
                "/import.js",
                "/worker.js",
                "/injected.js",
                "/wss",
            )

        /**
         * The other requests of the page, looked for in the frame: the WebView has no shared
         * worker, and the plain one throws before it asks; for plain http see [plainHttp].
         */
        val SCRIPTS_LOGGED = listOf("/shared-worker.js", "/fetch-http", "/ws")

        /**
         * [paths], plain http and ws requests of an https page, where the plain WebView sends them:
         * that of API 37 does, that of API 29 does not. The frame is checked for them at every level.
         */
        fun plainHttp(vararg paths: String): List<String> =
            if (Build.VERSION.SDK_INT >= API_37) paths.toList() else emptyList()

        /** The requests of the page's own styles, each by its path. */
        val STYLES =
            listOf(
                "/import.css",
                "/import-string.css",
                "/font.woff2",
                "/body.png",
                "/list.png",
                "/border.png",
                "/content.png",
                "/inline.png",
                "/cursor.png",
                "/shape.png",
                "/filter.svg",
            )

        /** The requests of the style sheet the page links: its import, its font and its image. */
        val SHEET = listOf("/sheet-import.css", "/sheet-font.woff", "/sheet-bg.png")

        /**
         * The requests of the styles that the plain WebView of each API level sends, by the CSS it
         * knows: API 29's takes the prefixed mask and no `image-set`, API 37's the plain mask and
         * `image-set`. They are looked for in the frame at every level.
         */
        val STYLES_BY_API =
            mapOf(
                Build.VERSION_CODES.Q to listOf("/mask.png"),
                API_37 to listOf("/mask2.png", "/set.png"),
            )

        /** All of [STYLES_BY_API]. */
        val STYLES_LOGGED = STYLES_BY_API.values.flatten().distinct()

        /** The newer API level the tests are run at. */
        const val API_37 = 37
    }
}
