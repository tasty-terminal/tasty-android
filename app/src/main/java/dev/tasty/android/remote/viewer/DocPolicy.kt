package dev.tasty.android.remote.viewer

import dev.tasty.android.remote.files.FileFormat
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale

/** The kinds of page the document frame shows. */
enum class DocKind {
    /**
     * A Markdown file, shown as the HTML the app made of it. No script runs, and only the app's
     * styles apply: those of its own files, never inline ones and never a style sheet of the
     * document's folder.
     */
    Markdown,

    /**
     * A diagram of a Markdown file, drawn by the app's scripts. The only kind where scripts run,
     * and only the ones that carry the page's nonce ([DocPage.scriptNonce]): the scripts the app
     * puts in. It is for the app's diagram pages only, never for a document's own HTML, and its
     * scripts are kept away from the network by the policy alone.
     */
    Diagram,

    /** An HTML file as it is. No script runs; its own inline styles apply. */
    Html,

    /** An SVG file as it is. No script runs. */
    Svg,
}

/** One document to show: what it is, where it is on the remote, and its text. */
class DocPage(
    val kind: DocKind,
    /**
     * The document's SFTP path, as the Explorer names it (no `.` or `..` part). Relative resources
     * are read from its folder and the folders under it.
     */
    val path: String,
    /** The page's HTML (for [DocKind.Svg], the SVG text). */
    val text: String,
    /**
     * The nonce the app's scripts in [text] carry (`<script nonce="…">`): set for
     * [DocKind.Diagram] only, from [DocPolicy.newNonce].
     */
    val scriptNonce: String? = null,
    /**
     * Files the app made for this page, by name, answered at `/p/<name>` ([DocAddress.MADE]): a
     * diagram drawn as an SVG image, the style of its math. Each name is one path part of a type
     * [DocPolicy.madeType] knows.
     */
    val files: Map<String, ByteArray> = emptyMap(),
    /**
     * The images the page asks for, each by its address as the document gives it (the renderer's
     * list of a Markdown page): the frame tells a resource read for one of them by that address
     * ([DocResource.address]).
     */
    val imageAddresses: List<String> = emptyList(),
) {
    init {
        require((kind == DocKind.Diagram) == (scriptNonce != null)) { "a nonce goes with a diagram page only" }
        if (scriptNonce != null) require(DocPolicy.isNonce(scriptNonce)) { "not a nonce the policy can carry" }
        for (name in files.keys) require(DocAddress.isMadeName(name)) { "not a name of a file the app made" }
    }
}

/** What a relative resource of a document may be. */
enum class ResourceKind {
    Image,
    Style,
    Font,

    /** A script of the app's own files; a document's own folder never gives one. */
    Script,
}

/** The type of a resource the frame answers, set by its extension and never by its content. */
data class ResourceType(
    val kind: ResourceKind,
    /** The type of the bytes answered. */
    val mime: String,
    /**
     * An image the WebView cannot draw (TIFF): the app answers it decoded and written again as
     * PNG, and [mime] is PNG's.
     */
    val toPng: Boolean = false,
)

/**
 * The rules every answer of the document frame follows: the content security policy of each kind
 * of document, the other headers, and the types of resource it answers.
 */
object DocPolicy {
    private val random = SecureRandom()

    /** A new random nonce for the app's scripts of one diagram page. */
    fun newNonce(): String {
        val bytes = ByteArray(NONCE_BYTES)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** Whether [text] can stand in a policy as a nonce: URL-safe base64 only. */
    fun isNonce(text: String): Boolean =
        text.length >= MIN_NONCE_LENGTH &&
            text.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }

    /**
     * The content security policy of a page of [kind]. Everything starts closed; the page's own
     * virtual origin may give images, styles and fonts. Only a diagram page runs scripts, those
     * with [nonce]; only an HTML page keeps its inline styles.
     */
    fun contentSecurityPolicy(
        kind: DocKind,
        nonce: String?,
    ): String {
        val scripts =
            when (kind) {
                DocKind.Diagram -> "'nonce-${requireNotNull(nonce) { "a diagram page needs a nonce" }}'"
                DocKind.Markdown, DocKind.Html, DocKind.Svg -> "'none'"
            }
        val styles =
            when (kind) {
                DocKind.Html -> "'self' 'unsafe-inline'"
                DocKind.Markdown, DocKind.Diagram, DocKind.Svg -> "'self'"
            }
        return listOf(
            "default-src 'none'",
            "script-src $scripts",
            "style-src $styles",
            "img-src 'self'",
            "font-src 'self'",
            "connect-src 'none'",
            "media-src 'none'",
            "object-src 'none'",
            "frame-src 'none'",
            "child-src 'none'",
            "worker-src 'none'",
            "manifest-src 'none'",
            "form-action 'none'",
            "base-uri 'none'",
        ).joinToString("; ")
    }

    /**
     * The headers of every answer of a page, refusals too: the policy of the page they belong to
     * and [closedHeaders]' others.
     */
    fun headers(
        kind: DocKind,
        nonce: String?,
    ): Map<String, String> = withPolicy(contentSecurityPolicy(kind, nonce))

    /**
     * The headers of an answer that belongs to no page shown (a refusal while none is, one to a
     * service worker): a policy that allows nothing, no caching, the type taken as given, no
     * referrer and no DNS prefetching. A page cannot turn prefetching back on once a header
     * turned it off.
     */
    fun closedHeaders(): Map<String, String> = withPolicy("default-src 'none'")

    private fun withPolicy(policy: String): Map<String, String> =
        linkedMapOf(
            "Content-Security-Policy" to policy,
            "Cache-Control" to "no-store",
            "X-Content-Type-Options" to "nosniff",
            "Referrer-Policy" to "no-referrer",
            "X-DNS-Prefetch-Control" to "off",
        )

    /**
     * The type a relative resource named [name] of a page of [kind] is answered as, or null for one
     * that is refused. A Markdown page takes no style sheet from the document's folder: its
     * styles are the app's.
     */
    fun resourceType(
        name: String,
        kind: DocKind,
    ): ResourceType? {
        val type = typeOf(name) ?: return null
        return when (type.kind) {
            ResourceKind.Script -> null
            ResourceKind.Style -> type.takeIf { kind != DocKind.Markdown }
            ResourceKind.Image, ResourceKind.Font -> type
        }
    }

    /**
     * The type a resource of [type] is answered as when the app gives the bytes as [given]: that
     * type for an image in place of an image (an image type only), the type of its extension
     * otherwise.
     */
    fun answeredType(
        type: ResourceType,
        given: String?,
    ): String = if (given != null && type.kind == ResourceKind.Image && given.startsWith("image/")) given else type.mime

    /**
     * The type a file the app made for a page, named [name], is answered as, or null for one it
     * does not make: an image (SVG or PNG) or a style sheet.
     */
    fun madeType(name: String): ResourceType? {
        val type = typeOf(name) ?: return null
        return type.takeIf { it.mime in MADE_TYPES }
    }

    /** The type one of the app's own files named [name] is answered as, or null for none. */
    fun bundledType(name: String): ResourceType? = typeOf(name)

    private fun typeOf(name: String): ResourceType? {
        val extension = FileFormat.extensionOf(name) ?: return null
        return TYPES[extension.lowercase(Locale.ROOT)]
    }

    private val MADE_TYPES = setOf("image/svg+xml", "image/png", "text/css")

    private const val NONCE_BYTES = 18
    private const val MIN_NONCE_LENGTH = 16

    private val TYPES: Map<String, ResourceType> =
        buildMap {
            fun put(
                kind: ResourceKind,
                mime: String,
                vararg extensions: String,
            ) {
                for (extension in extensions) put(extension, ResourceType(kind, mime))
            }
            put(ResourceKind.Image, "image/png", "png")
            put(ResourceKind.Image, "image/jpeg", "jpg", "jpeg")
            put(ResourceKind.Image, "image/gif", "gif")
            put(ResourceKind.Image, "image/webp", "webp")
            put(ResourceKind.Image, "image/bmp", "bmp")
            put(ResourceKind.Image, "image/x-icon", "ico")
            put(ResourceKind.Image, "image/svg+xml", "svg")
            for (extension in listOf(
                "tif",
                "tiff",
            )) {
                put(extension, ResourceType(ResourceKind.Image, "image/png", toPng = true))
            }
            put(ResourceKind.Style, "text/css", "css")
            put(ResourceKind.Font, "font/woff2", "woff2")
            put(ResourceKind.Font, "font/woff", "woff")
            put(ResourceKind.Font, "font/ttf", "ttf")
            put(ResourceKind.Font, "font/otf", "otf")
            put(ResourceKind.Script, "text/javascript", "js")
        }
}
