package dev.tasty.android.remote.viewer

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.WorkerThread
import dev.tasty.android.core.DocAttribute
import dev.tasty.android.core.DocBlocked
import dev.tasty.android.core.DocRenderException
import dev.tasty.android.core.DocRendered
import dev.tasty.android.core.MarkdownOptions
import dev.tasty.android.core.docDiagramSvgClean
import dev.tasty.android.core.docRenderHtml
import dev.tasty.android.core.docRenderMarkdown
import dev.tasty.android.core.docRenderSvg
import dev.tasty.android.remote.files.FileFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** A document drawn for the frame: its page, and what the viewer needs of it besides. */
class DocDrawn(
    val page: DocPage,
    /** The links of the page as the document gives them: link `n` is at `/l/<n>`. */
    val links: List<String>,
    /** The ids of the page's elements, the places a `#name` link can go. */
    val targets: List<String>,
    /** The kinds of image the renderer replaced, known before the frame asks. */
    val blocked: List<BlockedKind>,
) {
    // The page holds the remote document's text, which stays out of logs.
    override fun toString(): String = "DocDrawn(${page.kind}, links=${links.size}, targets=${targets.size})"
}

/** What rendering a document gave: its page, or why there is none. */
sealed interface DocRendering {
    class Drawn(
        val drawn: DocDrawn,
    ) : DocRendering

    data class Failed(
        val failure: WebViewFailure,
    ) : DocRendering
}

/** Turns the bytes of a document into its page; a test gives its own. */
fun interface DocRenderer {
    /** The page of the document [format] at [path] whose bytes are [bytes]. Blocks while it renders. */
    @WorkerThread
    fun render(
        format: FileFormat,
        path: String,
        bytes: ByteArray,
    ): DocRendering
}

/** Draws the mermaid diagrams of a Markdown document; a test gives its own. */
fun interface DiagramDrawer {
    /** What became of each of [sources], in their order. Blocks while they are drawn. */
    @WorkerThread
    fun draw(sources: List<String>): List<Diagram>
}

/**
 * The document viewer's way to the shared renderer (`doc_render` of the Rust core): a Markdown
 * page gets the app's style and the style of its math as files of its own, and its diagrams drawn
 * by [diagrams] as images; an HTML page gets the attributes of its document's `html` and `body`;
 * an SVG document is cleaned through the SVG allow list. A document that is not UTF-8 text, or
 * that is not the SVG its name says, is [WebViewFailure.DocFailed].
 *
 * [imageFailedWords] are the words of a failed image box of a Markdown page, in the app's language.
 */
class AppDocRenderer(
    private val imageFailedWords: String,
    private val diagrams: DiagramDrawer,
) : DocRenderer {
    @WorkerThread
    override fun render(
        format: FileFormat,
        path: String,
        bytes: ByteArray,
    ): DocRendering =
        try {
            when (format) {
                FileFormat.Markdown -> DocRendering.Drawn(markdown(path, bytes))

                FileFormat.Html -> DocRendering.Drawn(html(path, bytes))

                FileFormat.Svg -> DocRendering.Drawn(svg(path, bytes))

                FileFormat.Png, FileFormat.Jpeg, FileFormat.Gif, FileFormat.Webp, FileFormat.Bmp, FileFormat.Ico,
                FileFormat.Tiff,
                -> DocRendering.Failed(WebViewFailure.DocFailed(format))
            }
        } catch (_: DocRenderException) {
            DocRendering.Failed(WebViewFailure.DocFailed(format))
        }

    private fun markdown(
        path: String,
        bytes: ByteArray,
    ): DocDrawn {
        val first = docRenderMarkdown(bytes, MarkdownOptions(imageFailedWords, emptyList()))
        if (first.diagrams.isEmpty()) return markdownPage(path, first, emptyMap())
        val files = mutableMapOf<String, ByteArray>()
        val images =
            diagrams.draw(first.diagrams).mapIndexed { i, diagram ->
                val svg = (diagram as? Diagram.Drawn)?.svg ?: return@mapIndexed ""
                val clean =
                    try {
                        docDiagramSvgClean(svg)
                    } catch (_: DocRenderException) {
                        return@mapIndexed ""
                    }
                val name = "diagram-$i.svg"
                files[name] = clean.toByteArray(Charsets.UTF_8)
                DocAddress.MADE + name
            }
        if (files.isEmpty()) return markdownPage(path, first, emptyMap())
        val second = docRenderMarkdown(bytes, MarkdownOptions(imageFailedWords, images))
        return markdownPage(path, second, files)
    }

    private fun markdownPage(
        path: String,
        rendered: DocRendered,
        diagramFiles: Map<String, ByteArray>,
    ): DocDrawn {
        val files = diagramFiles.toMutableMap()
        files[DocPlaceholder.FAILED_ICON] = DocPlaceholder.failedIcon()
        if (rendered.style.isNotEmpty()) files[MATH_STYLE] = rendered.style.toByteArray(Charsets.UTF_8)
        val text =
            buildString {
                append("<!doctype html><html><head><meta charset=\"utf-8\">")
                append(sheet("${DocAddress.BUNDLED}$KATEX_STYLE"))
                append(sheet("${DocAddress.BUNDLED}$APP_STYLE"))
                if (MATH_STYLE in files) append(sheet("${DocAddress.MADE}$MATH_STYLE"))
                append("</head><body>").append(rendered.html).append("</body></html>")
            }
        return drawn(DocPage(DocKind.Markdown, path, text, files = files, imageAddresses = rendered.images), rendered)
    }

    private fun html(
        path: String,
        bytes: ByteArray,
    ): DocDrawn {
        val rendered = docRenderHtml(bytes)
        val text =
            buildString {
                append("<!doctype html><html").append(attributes(rendered.htmlAttributes)).append(">")
                append("<head><meta charset=\"utf-8\"></head>")
                append("<body").append(attributes(rendered.bodyAttributes)).append(">")
                append(rendered.html)
                append("</body></html>")
            }
        return drawn(DocPage(DocKind.Html, path, text), rendered)
    }

    private fun svg(
        path: String,
        bytes: ByteArray,
    ): DocDrawn {
        val rendered = docRenderSvg(bytes, true)
        return drawn(DocPage(DocKind.Svg, path, rendered.html), rendered)
    }

    private fun drawn(
        page: DocPage,
        rendered: DocRendered,
    ) = DocDrawn(page, rendered.links, rendered.targets, rendered.blocked.map(::blockedKind))

    companion object {
        /** The app's style of a Markdown page and KaTeX's, both of the app's own files. */
        const val APP_STYLE = "doc.css"
        const val KATEX_STYLE = "katex.min.css"

        /** The style of a Markdown page's math, a file the app makes for the page. */
        const val MATH_STYLE = "math.css"

        private fun sheet(href: String) = "<link rel=\"stylesheet\" href=\"$href\">"

        /** [attributes] as they stand in a start tag, each value quoted and escaped. */
        internal fun attributes(attributes: List<DocAttribute>): String =
            buildString {
                for (attribute in attributes) {
                    append(' ').append(attribute.name).append("=\"")
                    append(DocPlaceholder.escape(attribute.value)).append('"')
                }
            }

        /** The blocked kind of an image the renderer replaced. */
        fun blockedKind(blocked: DocBlocked): BlockedKind =
            when (blocked) {
                DocBlocked.WEB -> BlockedKind.Web
                DocBlocked.SCHEME -> BlockedKind.Scheme
                DocBlocked.OUTSIDE -> BlockedKind.Outside
                DocBlocked.TYPE -> BlockedKind.Type
            }
    }
}

/**
 * Draws diagrams in a [DiagramFrame] of [context] (the application's: the frame outlives no
 * screen but the viewer that made this), made on the main thread when it is first needed.
 * [close] lets it go.
 */
class AppDiagramDrawer(
    private val context: Context,
) : DiagramDrawer {
    private val main = Handler(Looper.getMainLooper())
    private var frame: DiagramFrame? = null
    private var closed = false

    @WorkerThread
    override fun draw(sources: List<String>): List<Diagram> {
        val result = AtomicReference<List<Diagram>>()
        val done = CountDownLatch(1)
        main.post {
            if (closed) {
                done.countDown()
                return@post
            }
            val shown = frame ?: DiagramFrame(context).also { frame = it }
            shown.draw(sources) {
                result.set(it)
                done.countDown()
            }
        }
        // The frame ends its drawings itself after its own wait; this one only keeps the thread
        // from waiting forever on a main thread that never ran the post.
        done.await(DiagramFrame.DRAW_WAIT_MS + DRAW_MARGIN_MS, TimeUnit.MILLISECONDS)
        return result.get() ?: List(sources.size) { Diagram.NotDrawn }
    }

    /** Lets the frame go; drawings under way are not drawn. Any thread. */
    fun close() {
        main.post {
            closed = true
            frame?.close()
            frame = null
        }
    }

    private companion object {
        const val DRAW_MARGIN_MS = 5_000L
    }
}
