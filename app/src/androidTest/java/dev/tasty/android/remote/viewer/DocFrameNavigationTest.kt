package dev.tasty.android.remote.viewer

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.remote.viewer.Attempts.TAP_DELAY_MS
import dev.tasty.android.remote.viewer.Attempts.assertHeard
import dev.tasty.android.remote.viewer.Attempts.page
import dev.tasty.android.remote.viewer.Attempts.staysOn
import dev.tasty.android.remote.viewer.Attempts.withPlain
import dev.tasty.android.remote.viewer.DocBench.Companion.settle
import dev.tasty.android.remote.viewer.DocBench.Companion.waitFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The frame stays on the page the app showed: links, refreshes, forms, scripts, frames, redirects
 * and the history take it nowhere, no window opens, nothing downloads and no permission is
 * granted. A link the user taps is handed to the app instead. Where a page could have gone
 * somewhere, a [PlainFrame] shows that the same page does.
 */
@RunWith(AndroidJUnit4::class)
class DocFrameNavigationTest {
    /** Loads [asset] in a plain WebView (tapping it when [tap]) and checks that [paths] were heard. */
    private fun plainReaches(
        bench: DocBench,
        lookout: Lookout,
        asset: String,
        paths: List<String>,
        tap: Boolean = false,
    ) {
        val from = lookout.heard.size
        withPlain(bench, lookout, asset) { plain ->
            if (tap) {
                settle(TAP_DELAY_MS)
                bench.tapOn(plain.view)
            }
            assertHeard(bench, lookout, asset, from, paths)
        }
    }

    @Test
    fun refreshesFormsAndScriptsTakeThePageNowhere() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                staysOn(bench, lookout, page(DocKind.Html, "nav-refresh.html", lookout))
                staysOn(bench, lookout, page(DocKind.Html, "nav-refresh-same.html", lookout))
                staysOn(bench, lookout, page(DocKind.Html, "nav-form-post.html", lookout), tap = true)
                staysOn(bench, lookout, page(DocKind.Html, "nav-form-same.html", lookout), tap = true)
                // Some WebView versions hand the tapped submit over as a link (not followed), others stop it first.
                staysOn(bench, lookout, page(DocKind.Html, "nav-form-get.html", lookout), tap = true, handsOver = 0..1)
                assertTrue(bench.links.toString(), bench.links.all { it.startsWith(lookout.url("/")) })
                val script = staysOn(bench, lookout, page(DocKind.Diagram, "nav-script.html", lookout))
                val results = Attempts.results(bench)
                bench.say("nav-script", "results" to results, "shown" to bench.shownUrl())
                assertEquals("first", results.getString("mark"))
                // The script's own move inside the page (a pushed state) left no history behind.
                assertEquals(1, results.getInt("historyLength"))
                val pushed =
                    DocAddress.of(script, "${Attempts.FOLDER}/nav-script.html").origin + "/r/home/dev/docs/pushed.html"
                assertEquals(pushed, bench.shownUrl())
                plainReaches(bench, lookout, "nav-refresh.html", listOf("/refresh"))
                plainReaches(bench, lookout, "nav-script.html", listOf("/href"))
                plainReaches(bench, lookout, "nav-form-post.html", listOf("/post"), tap = true)
            }
        }
    }

    @Test
    fun framesLoadNothingAndALinkIntoOneGoesNowhere() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                val heard = lookout.heard.size
                val generation = staysOn(bench, lookout, page(DocKind.Html, "nav-frame.html", lookout), tap = true)
                assertEquals(0, bench.asked(generation, "pic.svg"))
                assertEquals(
                    0,
                    bench.requests(generation).count {
                        it.url.endsWith("/inner.html") &&
                            it.route !is DocRoute.Refused
                    },
                )
                assertEquals(0, lookout.heard.size - heard)
                // In a plain WebView the frames load and the tapped link loads in the named one.
                plainReaches(
                    bench,
                    lookout,
                    "nav-frame.html",
                    listOf("/inner.html", "/pic.svg", "/srcdoc-image.png", "/into-frame"),
                    tap = true,
                )
            }
        }
    }

    @Test
    fun theHistoryDoesNotGoBackToAnEarlierPage() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                val first = bench.showAndWait(page(DocKind.Html, "history-a.html", lookout))
                settle()
                val second = staysOn(bench, lookout, page(DocKind.Diagram, "history-b.html", lookout))
                val results = Attempts.results(bench)
                bench.say("history", "results" to results)
                assertNotEquals(first, second)
                assertTrue(results.getString("after").contains("second document"))
                assertEquals(1, bench.requests(first).count { it.route == DocRoute.Document })
            }
        }
    }

    @Test
    fun aMoveInsideThePageKeepsNoHistoryToGoBackTo() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                val page = page(DocKind.Diagram, "history-same.html", lookout)
                val generation = staysOn(bench, lookout, page)
                val results = Attempts.results(bench)
                bench.say("history-same", "results" to results, "shown" to bench.shownUrl())
                val folder = DocAddress.of(generation, page.path).origin + "/r/home/dev/docs/"
                // The moves happen (no request, no other document) but none is kept: going back goes nowhere.
                assertEquals(folder + "pushed.html#part", results.getString("moved"))
                assertEquals(1, results.getInt("lengthAfterMoves"))
                assertFalse(results.toString(), results.has("popped"))
                assertEquals(folder + "pushed.html#part", results.getString("end"))
                // A tapped link to a part of the page: the frame stays on the page and keeps no
                // history. It goes before the plain WebView, whose late requests would count here.
                val hash = page(DocKind.Html, "history-hash.html", lookout)
                staysOn(bench, lookout, hash, tap = true, handsOver = 0..1)
                bench.say("history-hash", "shown" to bench.shownUrl(), "links" to bench.links)
                // A plain WebView keeps both moves and goes back through them.
                withPlain(bench, lookout, "history-same.html") { plain ->
                    assertTrue(waitFor { Attempts.results(bench, plain.view).has("end") })
                    val plainResults = Attempts.results(bench, plain.view)
                    bench.say("history-same-plain", "results" to plainResults)
                    assertTrue(plainResults.toString(), plainResults.getInt("lengthAfterMoves") >= 3)
                    assertTrue(plainResults.toString(), plainResults.has("popped"))
                    assertNotEquals(plainResults.getString("moved"), plainResults.getString("end"))
                }
            }
        }
    }

    @Test
    fun aRedirectIsNotFollowed() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                lookout.redirect("/redirect", lookout.url("/redirected"))
                val heard = lookout.heard.size
                staysOn(bench, lookout, page(DocKind.Html, "nav-redirect.html", lookout), tap = true, handsOver = 1..1)
                assertEquals(listOf(lookout.url("/redirect")), bench.links.toList())
                assertEquals(0, lookout.heard.size - heard)
                assertTrue(bench.seen<DocEvent.NavigationRefused>().none { it.redirect })
                // A plain WebView follows the link and then the redirect.
                plainReaches(bench, lookout, "nav-redirect.html", listOf("/redirect", "/redirected"), tap = true)
            }
        }
    }

    @Test
    fun aTappedLinkIsHandedOverAndNotFollowed() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                staysOn(
                    bench,
                    lookout,
                    page(DocKind.Markdown, "link-markdown.html", lookout),
                    tap = true,
                    handsOver =
                        1..1,
                )
                staysOn(bench, lookout, page(DocKind.Html, "link-blank.html", lookout), tap = true, handsOver = 1..1)
                val relative =
                    staysOn(
                        bench,
                        lookout,
                        page(DocKind.Html, "link-relative.html", lookout),
                        tap = true,
                        handsOver =
                            1..1,
                    )
                val other =
                    DocAddress.of(relative, "${Attempts.FOLDER}/link-relative.html").origin +
                        "/r/home/dev/docs/other.md#part"
                assertEquals(
                    listOf(lookout.url("/markdown-link"), lookout.url("/blank-target"), other),
                    bench.links.toList(),
                )
                assertEquals(0, bench.seen<DocEvent.WindowRefused>().size)
                plainReaches(bench, lookout, "link-blank.html", listOf("/blank-target"), tap = true)
            }
        }
    }

    @Test
    fun noWindowDownloadDialogOrPermission() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                val page = page(DocKind.Diagram, "windows.html", lookout)
                val generation = staysOn(bench, lookout, page)
                val results = Attempts.results(bench)
                bench.say("windows", "results" to results)
                bench.say("windows", "events" to bench.events.map { it.value }.filter { it !is DocEvent.Request })
                assertTrue(
                    results.optString("geolocationResult"),
                    results.optString("geolocationResult").startsWith("error:"),
                )
                assertTrue(results.getString("camera"), results.getString("camera").startsWith("rejected:"))
                assertTrue(results.getString("microphone"), results.getString("microphone").startsWith("rejected:"))
                // The downloads came to the frame, the one of the page's own folder among them, and
                // none started.
                val downloads = bench.seen<DocEvent.DownloadRefused>().map { it.url }
                val file = DocAddress.of(generation, page.path).origin + "/r/home/dev/docs/file.png"
                assertTrue(downloads.toString(), file in downloads)
                // The camera and the microphone were asked of the frame, which said no.
                assertTrue(bench.seen<DocEvent.PermissionRefused>().isNotEmpty())
                // The page's dialogs came to the frame and were not shown.
                assertTrue(bench.seen<DocEvent.DialogRefused>().size >= 3)
                // The view opens no window of its own, so it does not even ask for one.
                assertEquals(0, bench.seen<DocEvent.WindowRefused>().size)
                // A plain WebView that may open windows is asked for them, and starts downloads. Which
                // of the page's downloads reach it differs by version, so they are logged.
                lookout.serve("/file.png", "application/octet-stream", "x")
                withPlain(bench, lookout, "windows.html", windows = true) { plain ->
                    assertTrue(waitFor { plain.windowsOpened.get() >= 1 && plain.downloads.isNotEmpty() })
                    settle()
                    bench.say("windows-plain", "windows" to plain.windowsOpened.get(), "downloads" to plain.downloads)
                }
            }
        }
    }
}
