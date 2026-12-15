package dev.tasty.android.remote.viewer

import android.net.Uri
import dev.tasty.android.remote.viewer.DocBench.Companion.settle
import dev.tasty.android.remote.viewer.DocBench.Companion.waitFor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** The attempt pages of `doc-bench/` and what the tests do with them. */
object Attempts {
    /** The remote folder every attempt page stands in. */
    const val FOLDER = "/home/dev/docs"

    /** How long a page gets after it loaded before it is tapped. */
    const val TAP_DELAY_MS = 500L

    /**
     * The attempt page [asset] as a page of [kind] at [path], with the lookout's addresses. Its
     * `{{NONCE}}` is a fresh nonce, which the policy carries only for a diagram page.
     */
    fun page(
        kind: DocKind,
        asset: String,
        lookout: Lookout,
        path: String = "$FOLDER/$asset",
        values: Map<String, String> = emptyMap(),
    ): DocPage {
        val nonce = DocPolicy.newNonce()
        val text = fill(asset, lookout, values, nonce)
        return DocPage(kind, path, text, nonce.takeIf { kind == DocKind.Diagram })
    }

    /** The attempt page [asset] for a [PlainFrame]: every script of it runs there anyway. */
    fun plain(
        asset: String,
        lookout: Lookout,
        values: Map<String, String> = emptyMap(),
    ): String = fill(asset, lookout, values, "plain")

    private fun fill(
        asset: String,
        lookout: Lookout,
        values: Map<String, String>,
        nonce: String,
    ): String {
        var text = lookout.fill(DocBench.asset(asset)).replace("{{NONCE}}", nonce)
        for ((key, value) in values) text = text.replace("{{$key}}", value)
        return text
    }

    /**
     * Shows [asset] in a [PlainFrame] in place of the frame, served by the lookout at its own
     * address, so that every address of the page that is not the outside's own goes to the
     * lookout too and is heard there by its path. Runs [block] with it and lets it go.
     */
    fun <T> withPlain(
        bench: DocBench,
        lookout: Lookout,
        asset: String,
        values: Map<String, String> = emptyMap(),
        windows: Boolean = false,
        block: (PlainFrame) -> T,
    ): T {
        val type = if (asset.endsWith(".svg")) "image/svg+xml" else "text/html"
        lookout.serve("/$asset", type, plain(asset, lookout, values))
        val plain = bench.onMain { PlainFrame(it, windows = windows) }
        try {
            bench.swapIn(plain.view)
            bench.onMain { plain.view.loadUrl(lookout.url("/$asset")) }
            assertTrue("the plain page $asset did not load", waitFor { plain.finished.isNotEmpty() })
            return block(plain)
        } finally {
            bench.onMain { plain.view.destroy() }
        }
    }

    /**
     * Checks that every path of [paths] reached the lookout, each by a request of its own, and
     * logs all the paths it heard since [from] (its count of heard requests before).
     */
    fun assertHeard(
        bench: DocBench,
        lookout: Lookout,
        label: String,
        from: Int,
        paths: List<String>,
    ) {
        waitFor { paths.all { path -> lookout.heard.drop(from).any { it.path == path } } }
        settle()
        val heard = lookout.heard.drop(from)
        bench.say(
            "$label-plain",
            "heard" to heard.map { "${it.method} ${it.path}${if (it.upgrade) " upgrade" else ""}" },
        )
        for (path in paths) assertTrue("$label: $path was not heard in $heard", heard.any { it.path == path })
    }

    /** Shows [page] (tapping it when [tap]) and checks that the frame is still on it, untouched. */
    fun staysOn(
        bench: DocBench,
        lookout: Lookout,
        page: DocPage,
        tap: Boolean = false,
        handsOver: IntRange = 0..0,
    ): Long {
        val connections = lookout.connections
        val links = bench.links.size
        val generation = bench.showAndWait(page)
        if (tap) {
            settle(TAP_DELAY_MS)
            bench.tap()
        }
        settle()
        for (request in bench.requests(generation)) {
            bench.say(
                "navigation",
                "page" to page.path,
                "main" to request.mainFrame,
                "route" to request.route,
                "url" to request.url,
            )
        }
        bench.say("navigation", "page" to page.path, "refused" to bench.seen<DocEvent.NavigationRefused>())
        assertEquals(page.path, 0, lookout.connections - connections)
        assertEquals(page.path, emptyList<DocEvent.Request>(), otherNavigations(bench))
        val documents = bench.requests(generation).count { it.route == DocRoute.Document }
        assertEquals(page.path, 1, documents)
        assertEquals(page.path, emptyList<String>(), otherPages(bench, shownUrls(bench)))
        assertTrue("${page.path} ${bench.links}", bench.links.size - links in handsOver)
        assertEquals(page.path, DocAddress.of(generation, page.path).host, Uri.parse(bench.shownUrl()).host)
        assertEquals(page.path, 1, bench.historySize())
        return generation
    }

    private fun shownUrls(bench: DocBench): Set<String> =
        bench
            .seen<DocEvent.Request>()
            .filter { it.route == DocRoute.Document }
            .map { it.url }
            .toSet()

    /** The address a [PlainFrame] loads an attempt page from so that its relative ones go to the lookout. */
    fun lookoutBase(lookout: Lookout): String = lookout.url("/")

    /** The results the page's script kept in `window.__results`. */
    fun results(
        bench: DocBench,
        view: android.webkit.WebView = bench.frame.view,
    ): JSONObject {
        val json = bench.evalIn(view, "window.__results || null")
        return if (json == "null") JSONObject() else JSONObject(json)
    }

    /** The top level requests other than the page itself, of any generation. */
    fun otherNavigations(bench: DocBench): List<DocEvent.Request> =
        bench.seen<DocEvent.Request>().filter { it.mainFrame && it.route != DocRoute.Document }

    /** The pages that started loading other than the ones the app showed. */
    fun otherPages(
        bench: DocBench,
        shown: Set<String>,
    ): List<String> = bench.seen<DocEvent.PageStarted>().map { it.url }.filter { it !in shown }
}
