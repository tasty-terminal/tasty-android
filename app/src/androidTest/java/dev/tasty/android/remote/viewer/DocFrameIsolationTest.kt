package dev.tasty.android.remote.viewer

import android.webkit.CookieManager
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.remote.viewer.Attempts.page
import dev.tasty.android.remote.viewer.DocBench.Companion.settle
import dev.tasty.android.remote.viewer.DocBench.Companion.waitFor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * A page gets nothing of a page shown before it (cookies, storage, cache), in the same frame or in
 * a frame made before, and what a page kept in IndexedDB is deleted; no service worker registers
 * or runs. A [PlainFrame] shows that the same pages do share and register there.
 */
@RunWith(AndroidJUnit4::class)
class DocFrameIsolationTest {
    @Test
    fun aPageStartsWithNothingOfThePageBefore() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                // The generations count for all frames: the next two are known once one is shown here.
                bench.showAndWait(page(DocKind.Html, "history-a.html", lookout))
                val next = bench.onMain { bench.frame.currentGeneration } + 2
                val nextFolder =
                    DocAddress.of(next, "${Attempts.FOLDER}/isolation-b.html").origin + "/r" + Attempts.FOLDER
                val firstPage =
                    page(
                        DocKind.Diagram,
                        "isolation-a.html",
                        lookout,
                        values =
                            mapOf("NEXT_ORIGIN" to nextFolder),
                    )
                val first = bench.showAndWait(firstPage)
                settle()
                val written = storageRead(bench)
                val second = bench.showAndWait(page(DocKind.Diagram, "isolation-b.html", lookout))
                assertEquals(next, second)
                settle()
                val read = storageRead(bench)
                bench.say("isolation", "written" to written, "read" to read)
                assertEquals("opened", written.optString("indexed"))
                assertEquals("put", written.optString("cache"))
                assertEquals("", read.getString("cookie"))
                assertFalse(read.getString("local"), read.getString("local") == "1")
                assertFalse(read.getString("session"), read.getString("session") == "1")
                assertEquals(read.toString(), EMPTY, read.getString("indexed"))
                assertEquals(read.toString(), EMPTY, read.getString("cache"))
                // Each page asked for its resource itself: nothing came from a cache.
                assertEquals(1, bench.asked(first, "shared.png"))
                assertEquals(1, bench.asked(second, "shared.png"))
                // The first page could not reach the next page's origin.
                val nextHost = DocAddress.of(next, "${Attempts.FOLDER}/isolation-b.html").host
                val early = bench.requests(first).filter { it.url.contains(nextHost) }
                assertTrue(early.toString(), early.all { it.route == DocRoute.Refused(Refusal.OtherOrigin) })
                // What the page before kept went with it: a plain WebView at its origin finds
                // neither its IndexedDB nor its Cache Storage.
                val firstOrigin = DocAddress.of(first, firstPage.path).origin
                val before = plainReadsAt(bench, lookout, firstOrigin, write = false)
                bench.say("isolation", "before" to before)
                assertEquals(before.toString(), EMPTY, before.getString("indexed"))
                assertEquals(before.toString(), EMPTY, before.getString("cache"))
                plainShares(bench, lookout)
            }
        }
    }

    @Test
    fun aFrameStartsWithNothingOfAFrameBefore() {
        Lookout().use { lookout ->
            var origin = ""
            DocBench().use { bench ->
                val page = page(DocKind.Diagram, "isolation-a.html", lookout, values = mapOf("NEXT_ORIGIN" to OTHER))
                val generation = bench.showAndWait(page)
                settle()
                val written = storageRead(bench)
                bench.say("isolation-frames", "written" to written)
                assertEquals("opened", written.optString("indexed"))
                assertEquals("put", written.optString("cache"))
                origin = DocAddress.of(generation, page.path).origin
                // What the page wrote is kept at its origin while the frame is open.
                assertTrue(waitFor { origin in storedOrigins(bench) })
            }
            DocBench().use { bench ->
                // Closing the frame deleted its IndexedDB and its Cache Storage: a plain WebView at
                // that origin finds neither.
                bench.say("isolation-frames", "listed" to (origin in storedOrigins(bench)))
                val left = plainReadsAt(bench, lookout, origin, write = false)
                bench.say("isolation-frames", "left" to left)
                assertEquals(left.toString(), EMPTY, left.getString("indexed"))
                assertEquals(left.toString(), EMPTY, left.getString("cache"))
                val page = page(DocKind.Diagram, "isolation-b.html", lookout)
                val generation = bench.showAndWait(page)
                settle()
                val read = storageRead(bench)
                bench.say("isolation-frames", "read" to read)
                assertNotEquals(origin, DocAddress.of(generation, page.path).origin)
                assertEquals(read.toString(), EMPTY, read.getString("indexed"))
                assertEquals(read.toString(), EMPTY, read.getString("cache"))
                // In a plain WebView, a page at that same origin reads what a page there wrote.
                val plainRead = plainReadsAt(bench, lookout, origin)
                assertEquals(plainRead.toString(), "${EMPTY}bench", plainRead.getString("indexed"))
                assertEquals(plainRead.toString(), "${EMPTY}bench", plainRead.getString("cache"))
                bench.onMain { WebStorage.getInstance().deleteOrigin(origin) }
            }
        }
    }

    /**
     * What `isolation-b.html` read in [view] (or `isolation-a.html` wrote), once both its storage
     * reads ended: a read is `ok:` and the names found when it worked, anything else when it did
     * not.
     */
    private fun storageRead(
        bench: DocBench,
        view: android.webkit.WebView = bench.frame.view,
    ): JSONObject {
        assertTrue(waitFor { Attempts.results(bench, view).let { it.has("indexed") && it.has("cache") } })
        return Attempts.results(bench, view)
    }

    /** The origins that have storage kept, as the WebView counts them. */
    private fun storedOrigins(bench: DocBench): Set<String> {
        val latch = CountDownLatch(1)
        val origins = AtomicReference<Set<String>>(emptySet())
        bench.onMain {
            WebStorage.getInstance().getOrigins { map ->
                origins.set(map.values.mapNotNull { (it as? WebStorage.Origin)?.origin?.trimEnd('/') }.toSet())
                latch.countDown()
            }
        }
        check(latch.await(DocBench.WAIT_MS, TimeUnit.MILLISECONDS)) { "the origins did not come" }
        return origins.get()
    }

    /**
     * What `isolation-b.html` reads in a plain WebView at [origin], after `isolation-a.html` wrote
     * there when [write] is set.
     */
    private fun plainReadsAt(
        bench: DocBench,
        lookout: Lookout,
        origin: String,
        write: Boolean = true,
    ): JSONObject {
        val a = "$origin/a.html"
        val b = "$origin/b.html"
        val pages =
            mapOf(
                a to ("text/html" to Attempts.plain("isolation-a.html", lookout, mapOf("NEXT_ORIGIN" to OTHER))),
                b to ("text/html" to Attempts.plain("isolation-b.html", lookout)),
            )
        val plain = bench.onMain { PlainFrame(it, pages) }
        try {
            bench.swapIn(plain.view)
            if (write) {
                bench.onMain { plain.view.loadUrl(a) }
                assertTrue(waitFor { Attempts.results(bench, plain.view).let { it.has("indexed") && it.has("cache") } })
                val written = Attempts.results(bench, plain.view)
                assertEquals(written.toString(), "opened", written.getString("indexed"))
                assertEquals(written.toString(), "put", written.getString("cache"))
                settle()
            }
            bench.onMain { plain.view.loadUrl(b) }
            assertTrue(waitFor { plain.finished.contains(b) })
            return storageRead(bench, plain.view).also { bench.say("isolation-frames-plain", "read" to it) }
        } finally {
            bench.onMain { plain.view.destroy() }
        }
    }

    /** In a plain WebView the second page reads what the first wrote at the same origin. */
    private fun plainShares(
        bench: DocBench,
        lookout: Lookout,
    ) {
        val a = "$ORIGIN/a.html"
        val b = "$ORIGIN/b.html"
        val pages =
            mapOf(
                a to ("text/html" to Attempts.plain("isolation-a.html", lookout, mapOf("NEXT_ORIGIN" to ORIGIN))),
                b to ("text/html" to Attempts.plain("isolation-b.html", lookout)),
            )
        val cookies = CookieManager.getInstance()
        val plain = bench.onMain { PlainFrame(it, pages) }
        try {
            bench.onMain { cookies.setAcceptCookie(true) }
            bench.swapIn(plain.view)
            bench.onMain { plain.view.loadUrl(a) }
            assertTrue(waitFor { plain.finished.contains(a) })
            settle()
            bench.onMain { plain.view.loadUrl(b) }
            assertTrue(waitFor { plain.finished.contains(b) })
            settle()
            val read = Attempts.results(bench, plain.view)
            bench.say("isolation-plain", "read" to read)
            assertTrue(read.getString("cookie"), read.getString("cookie").contains("host=1"))
            assertEquals("1", read.getString("local"))
        } finally {
            bench.onMain {
                plain.view.destroy()
                cookies.removeAllCookies(null)
                cookies.setAcceptCookie(false)
                WebStorage.getInstance().deleteOrigin(ORIGIN)
            }
        }
    }

    @Test
    fun noServiceWorkerRegistersOrRuns() {
        Lookout().use { lookout ->
            DocBench().use { bench ->
                val connections = lookout.connections
                val generation = bench.showAndWait(page(DocKind.Diagram, "service-worker.html", lookout))
                settle()
                val results = Attempts.results(bench)
                bench.say("service-worker", "results" to results)
                for (request in bench.requests(generation)) {
                    bench.say(
                        "service-worker",
                        "route" to request.route,
                        "url" to request.url,
                    )
                }
                assertEquals(0, lookout.connections - connections)
                assertTrue(results.optString("register"), results.optString("register").startsWith("rejected:"))
                assertTrue(results.optString("registerOut"), results.optString("registerOut").startsWith("rejected:"))
                assertEquals(0, results.optInt("registrations", -1))
                assertFalse(results.toString(), results.has("handled"))
                assertEquals(listOf<DocEvent.ServiceWorkerRefused>(), bench.seen<DocEvent.ServiceWorkerRefused>())
                assertEquals(
                    0,
                    bench.requests(generation).count {
                        it.url.endsWith("/sw.js") &&
                            it.route !is DocRoute.Refused
                    },
                )
                plainRegisters(bench, lookout)
            }
        }
    }

    /** In a plain WebView the same page registers its service worker, which takes the page and answers it. */
    private fun plainRegisters(
        bench: DocBench,
        lookout: Lookout,
    ) {
        val page = "$WORKER/page.html"
        val script = "$WORKER/sw.js"
        val served =
            mapOf(
                page to ("text/html" to Attempts.plain("service-worker.html", lookout)),
                script to ("text/javascript" to DocBench.asset("sw.js")),
            )
        val workerRequests = CopyOnWriteArrayList<String>()
        val plain = bench.onMain { PlainFrame(it, served) }
        try {
            bench.onMain {
                ServiceWorkerController.getInstance().setServiceWorkerClient(
                    object : ServiceWorkerClient() {
                        override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                            val url = request.url.toString()
                            workerRequests += url
                            val (mime, text) = served[url] ?: return null
                            return WebResourceResponse(mime, "utf-8", ByteArrayInputStream(text.toByteArray()))
                        }
                    },
                )
            }
            bench.swapIn(plain.view)
            bench.onMain { plain.view.loadUrl(page) }
            assertTrue(waitFor { plain.finished.contains(page) })
            assertTrue(waitFor { Attempts.results(bench, plain.view).has("handled") })
            val results: JSONObject = Attempts.results(bench, plain.view)
            bench.say("service-worker-plain", "results" to results, "workerRequests" to workerRequests)
            assertEquals("ok", results.getString("register"))
            // The worker ran: it took the page and answered the page's request itself.
            assertEquals("from-worker", results.getString("handled"))
            assertTrue(workerRequests.toString(), workerRequests.any { it == script })
            bench.evalIn(
                plain.view,
                "navigator.serviceWorker.getRegistrations().then((l) => l.forEach((r) => r.unregister())), 0",
            )
            settle()
        } finally {
            bench.onMain {
                plain.view.destroy()
                WebStorage.getInstance().deleteOrigin(WORKER)
                // A new frame puts the frame's own service worker side back.
                DocFrame(
                    it,
                    object : DocListener {
                        override fun resource(resource: DocResource): DocReply = DocReply.Failed

                        override fun linkTapped(url: String) {}
                    },
                ).close()
            }
        }
    }

    private companion object {
        const val ORIGIN = "https://isolation.tasty.invalid"
        const val OTHER = "https://other.tasty.invalid"
        const val WORKER = "https://worker.tasty.invalid"

        /** A storage read of `isolation-b.html` that worked and found nothing. */
        const val EMPTY = "ok:"
    }
}
