package dev.tasty.android.remote.viewer

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONTokener

/** What became of one mermaid diagram of a document. */
sealed interface Diagram {
    /** Mermaid drew it: the SVG text as mermaid gave it, which the app cleans before it shows it. */
    data class Drawn(
        val svg: String,
    ) : Diagram

    /**
     * Mermaid did not draw it: it could not read the source, the WebView cannot run mermaid, or
     * the drawing did not end in time. The document shows the source as a code block.
     */
    data object NotDrawn : Diagram
}

/**
 * Draws the mermaid diagrams of a Markdown document away from the document, which runs no script:
 * in a diagram page of a frame of its own that is shown nowhere. The page runs only the bundled
 * mermaid and the app's script, both with the page's nonce, under the frame's policy (no network,
 * no other origin). Mermaid draws with `securityLevel: "strict"` and its dark theme (the app has
 * only the Mocha tokens). The sources stand in the page as text, never as markup.
 */
@MainThread
class DiagramFrame(
    context: Context,
    bundled: BundledFiles = BundledFiles.of(context.assets),
) {
    private val main = Handler(Looper.getMainLooper())

    private val frame =
        DocFrame(
            context,
            object : DocListener {
                // The page asks for nothing of the remote: only the bundled mermaid, which the
                // frame answers itself.
                override fun resource(resource: DocResource): DocReply = DocReply.Failed

                override fun linkTapped(url: String) {
                    // The diagram page has no links of its own.
                }

                override fun observed(event: DocEvent) {
                    if (webViewFailure(event) != null) main.post { end(null) }
                }
            },
            bundled,
        )

    private class Asked(
        val count: Int,
        /** The nonce of the page this call shows: the page keeps its drawings under it. */
        val nonce: String,
        val done: (List<Diagram>) -> Unit,
    )

    private var asked: Asked? = null
    private var closed = false

    /**
     * Draws [sources], one diagram each, and gives what became of each in their order to [done]
     * (on the main thread). A call while drawings are under way ends those first: each of them
     * is not drawn.
     */
    fun draw(
        sources: List<String>,
        done: (List<Diagram>) -> Unit,
    ) {
        end(null)
        if (closed || sources.isEmpty()) {
            done(List(sources.size) { Diagram.NotDrawn })
            return
        }
        val nonce = DocPolicy.newNonce()
        val next = Asked(sources.size, nonce, done)
        asked = next
        frame.show(DocPage(DocKind.Diagram, PAGE_PATH, page(sources, nonce), nonce))
        main.postDelayed({ if (asked === next) end(null) }, DRAW_WAIT_MS)
        poll(next)
    }

    /** Lets the frame go; drawings under way are not drawn. */
    fun close() {
        end(null)
        closed = true
        frame.close()
    }

    private fun poll(current: Asked) {
        if (asked !== current) return
        // The page of an earlier call can still stand in the frame while this call's page waits to
        // be loaded; its drawings are kept under its own nonce and are not taken for these.
        frame.view.evaluateJavascript(results(current.nonce)) { json ->
            val drawn = read(json, current.count)
            if (drawn != null) {
                if (asked === current) end(drawn)
            } else {
                main.postDelayed({ poll(current) }, POLL_MS)
            }
        }
    }

    /** Ends the drawings under way with [drawn], or with none drawn. */
    private fun end(drawn: List<Diagram>?) {
        val current = asked ?: return
        asked = null
        current.done(drawn ?: List(current.count) { Diagram.NotDrawn })
    }

    companion object {
        /** The path the diagram page stands at: it names no file of the remote. */
        private const val PAGE_PATH = "/diagrams.html"

        /** How long the drawings of one call get, all of them. */
        const val DRAW_WAIT_MS = 30_000L
        private const val POLL_MS = 100L

        /** Whether mermaid draws its labels as HTML (a foreignObject) or as SVG text. */
        private const val HTML_LABELS = false

        /** Where the page of the call with [nonce] keeps its drawings. */
        private fun key(nonce: String): String = "window['tastyDiagrams-$nonce']"

        /** The drawings of the page of the call with [nonce], or null while it has not given them. */
        private fun results(nonce: String): String = "${key(nonce)} || null"

        /**
         * The page that draws [sources] with mermaid. The app's script is of the oldest
         * JavaScript, so that a WebView too old for mermaid still runs it and gives none drawn.
         */
        internal fun page(
            sources: List<String>,
            nonce: String,
        ): String =
            buildString {
                append("<!doctype html><html><head><meta charset=\"utf-8\"></head><body>")
                for ((i, source) in sources.withIndex()) {
                    append("<pre hidden id=\"d$i\">").append(DocPlaceholder.escape(source)).append("</pre>")
                }
                append("<script nonce=\"$nonce\" src=\"/a/$MERMAID\"></script>")
                append("<script nonce=\"$nonce\">").append(script(sources.size, nonce)).append("</script>")
                append("</body></html>")
            }

        private fun script(
            count: Int,
            nonce: String,
        ): String =
            """
            (function () {
              var n = $count, out = [], i = 0;
              function end() { ${key(nonce)} = JSON.stringify(out); }
              function none() { for (; i < n; i++) out.push(null); end(); }
              if (typeof mermaid !== 'object' || !mermaid) { none(); return; }
              try {
                mermaid.initialize({ startOnLoad: false, securityLevel: 'strict', theme: 'dark',
                  htmlLabels: $HTML_LABELS, flowchart: { htmlLabels: $HTML_LABELS } });
              } catch (e) { none(); return; }
              function next() {
                if (i >= n) { end(); return; }
                var k = i++;
                var text = document.getElementById('d' + k).textContent;
                var drawing;
                try {
                  drawing = mermaid.render('tasty-diagram-' + k, text);
                } catch (e) { out.push(null); next(); return; }
                Promise.resolve(drawing).then(
                  function (r) { out.push(r && typeof r.svg === 'string' ? r.svg : null); },
                  function () { out.push(null); }).then(next);
              }
              next();
            })();
            """.trimIndent()

        /**
         * The drawings in [json], the result of [results], or null when the page has not given
         * them yet. A result that is not [count] drawings is none drawn.
         */
        internal fun read(
            json: String?,
            count: Int,
        ): List<Diagram>? {
            val text =
                try {
                    JSONTokener(json ?: return null).nextValue() as? String ?: return null
                } catch (_: JSONException) {
                    return null
                }
            val array =
                try {
                    JSONArray(text)
                } catch (_: JSONException) {
                    return List(count) { Diagram.NotDrawn }
                }
            if (array.length() != count) return List(count) { Diagram.NotDrawn }
            return List(count) { i ->
                val svg = array.opt(i)
                if (svg is String) Diagram.Drawn(svg) else Diagram.NotDrawn
            }
        }

        /** The bundled mermaid's file name. */
        const val MERMAID = "mermaid.min.js"
    }
}
