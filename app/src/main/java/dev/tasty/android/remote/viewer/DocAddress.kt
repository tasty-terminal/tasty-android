package dev.tasty.android.remote.viewer

import dev.tasty.android.remote.files.SftpPath
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.util.Locale

/** What the document frame does with one request of the page it shows. */
sealed interface DocRoute {
    /** The page itself, at the one navigation the app started. */
    data object Document : DocRoute

    /** One of the app's own files ([DocAddress.BUNDLED]): its style, fonts and scripts. */
    data class Bundled(
        val name: String,
        val type: ResourceType,
    ) : DocRoute

    /** A file the app made for the page ([DocPage.files]): a diagram drawn as an image, a style. */
    data class Made(
        val name: String,
        val type: ResourceType,
    ) : DocRoute

    /** A file of the document's folder or a folder under it, to be read from the remote. */
    data class Resource(
        /** The SFTP path, in the document's folder or under it. */
        val path: String,
        val type: ResourceType,
    ) : DocRoute

    /** Answered with an empty failure. */
    data class Refused(
        val reason: Refusal,
    ) : DocRoute
}

/** Why a request was refused. */
enum class Refusal {
    /** A method other than GET (a form, a ping). */
    NotGet,

    /** Another origin than the page's own: the network, a local scheme, another document. */
    OtherOrigin,

    /** A top level navigation other than the one the app started. */
    Navigation,

    /** A path outside the document's folder. */
    OutsideFolder,

    /** A path that does not read as one: bad escapes, an escaped separator or NUL, a `..` left. */
    BadPath,

    /**
     * A type the frame does not answer (a document, a script, an unknown extension), or a style
     * sheet of the document's folder for a Markdown page.
     */
    Type,
}

/**
 * The virtual origin of one document and the map between its addresses and remote paths. Every
 * document gets its own origin, named after its generation and the run of the app ([RUN]), so no
 * two documents share one: not in one frame, not in two frames, not across runs of the app.
 * Nothing of one document (its answers, its storage) belongs to another one's origin.
 *
 * Addresses: the page is at `/r/<folders>/<name>` for an absolute SFTP path and `/h/<folders>/<name>`
 * for one under the home folder, each name percent-encoded; the app's own files are at
 * `/a/<name>` ([BUNDLED]) and the files it made for the page at `/p/<name>` ([MADE]). A relative
 * address in the page resolves against the page's, so a path under its folder maps back to the
 * remote folder.
 */
class DocAddress private constructor(
    val generation: Long,
    /** The document's SFTP path. */
    val documentPath: String,
    run: String,
    private val absolute: Boolean,
    private val folder: List<String>,
    name: String,
) {
    /** The host of this document's origin. */
    val host: String = "g$generation-$run$HOST_SUFFIX"

    /** The origin, scheme and host. */
    val origin: String = "https://$host"

    /** The path of the page's address, percent-encoded. */
    val documentUrlPath: String =
        buildString {
            append(if (absolute) ABSOLUTE else HOME)
            for (part in folder + name) append('/').append(encode(part))
        }

    /** The address the frame loads the page from. */
    val documentUrl: String = origin + documentUrlPath

    /**
     * What to do with a request for [url] made with [method] by a page of [kind], where [mainFrame]
     * tells a top level navigation. The answer never sends a request out: anything that is not
     * this origin is refused.
     */
    fun route(
        method: String,
        url: String,
        mainFrame: Boolean,
        kind: DocKind,
    ): DocRoute {
        val uri =
            try {
                URI(url)
            } catch (_: URISyntaxException) {
                return DocRoute.Refused(Refusal.BadPath)
            }
        if (sameOrigin(url) == null) return DocRoute.Refused(Refusal.OtherOrigin)
        if (!method.equals("GET", ignoreCase = true)) return DocRoute.Refused(Refusal.NotGet)
        val rawPath = uri.rawPath ?: return DocRoute.Refused(Refusal.BadPath)
        if (mainFrame) {
            return if (rawPath == documentUrlPath &&
                uri.rawQuery == null
            ) {
                DocRoute.Document
            } else {
                DocRoute.Refused(Refusal.Navigation)
            }
        }
        val parts = decodePath(rawPath) ?: return DocRoute.Refused(Refusal.BadPath)
        if (parts.firstOrNull() == BUNDLED.trim('/')) {
            val file = parts.drop(1).singleOrNull() ?: return DocRoute.Refused(Refusal.OutsideFolder)
            if (!BUNDLED_NAME.matches(file)) return DocRoute.Refused(Refusal.BadPath)
            val type = DocPolicy.bundledType(file) ?: return DocRoute.Refused(Refusal.Type)
            return DocRoute.Bundled(file, type)
        }
        if (parts.firstOrNull() == MADE.trim('/')) {
            val file = parts.drop(1).singleOrNull() ?: return DocRoute.Refused(Refusal.OutsideFolder)
            if (!BUNDLED_NAME.matches(file)) return DocRoute.Refused(Refusal.BadPath)
            val type = DocPolicy.madeType(file) ?: return DocRoute.Refused(Refusal.Type)
            return DocRoute.Made(file, type)
        }
        val root = if (absolute) ABSOLUTE.trim('/') else HOME.trim('/')
        if (parts.firstOrNull() != root) return DocRoute.Refused(Refusal.OutsideFolder)
        val under = parts.drop(1)
        if (under.size <= folder.size || under.subList(0, folder.size) != folder) {
            return DocRoute.Refused(Refusal.OutsideFolder)
        }
        val rest = under.drop(folder.size)
        val type = DocPolicy.resourceType(rest.last(), kind) ?: return DocRoute.Refused(Refusal.Type)
        return DocRoute.Resource(remotePath(folder + rest), type)
    }

    /**
     * The number of the link at [url], when it is an app link of this origin (`/l/<number>`, see
     * [LINKS]); null for any other address. The app writes every link of a page as one, and keeps
     * what the page gave in its own table under that number.
     */
    fun linkOf(url: String): Int? {
        val uri = sameOrigin(url) ?: return null
        if (uri.rawQuery != null || uri.rawFragment != null) return null
        val number = uri.rawPath?.removePrefix(LINKS)?.takeIf { it != uri.rawPath } ?: return null
        if (!LINK_NUMBER.matches(number)) return null
        return number.toIntOrNull()
    }

    /**
     * The SFTP path an address of this origin names, when it is one of a remote file of this
     * document's kind of path (absolute or under the home folder): the document's own address
     * gives [documentPath]. Null for another origin, the app's files and links, and a path that
     * does not read as one. The query and the fragment are left out.
     */
    fun remotePathOf(url: String): String? {
        val uri = sameOrigin(url) ?: return null
        val parts = decodePath(uri.rawPath ?: return null) ?: return null
        val root = if (absolute) ABSOLUTE.trim('/') else HOME.trim('/')
        if (parts.size < 2 || parts.first() != root) return null
        return remotePath(parts.drop(1))
    }

    /**
     * The SFTP path of the resource the page of [kind] asks for at [reference], an address as the
     * page gives it, resolved against the page's address as the WebView reads an address: without
     * the controls and spaces at either end, without a tab or newline inside, and with `\` read
     * as `/`. Null when it does not name a resource the frame reads from the remote.
     */
    fun resourcePathOf(
        reference: String,
        kind: DocKind,
    ): String? {
        val read =
            reference
                .trim { it <= ' ' }
                .filterNot { it == '\t' || it == '\n' || it == '\r' }
                .replace('\\', '/')
        val url =
            try {
                URI(documentUrl).resolve(URI(read)).toString()
            } catch (_: URISyntaxException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
        return (route("GET", url, mainFrame = false, kind) as? DocRoute.Resource)?.path
    }

    private fun sameOrigin(url: String): URI? {
        val uri =
            try {
                URI(url)
            } catch (_: URISyntaxException) {
                return null
            }
        val same =
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host.equals(host, ignoreCase = true) &&
                (uri.port == -1 || uri.port == HTTPS_PORT) &&
                uri.rawUserInfo == null
        return uri.takeIf { same }
    }

    private fun remotePath(parts: List<String>): String {
        val joined = parts.joinToString("/")
        return if (absolute) SftpPath.ROOT + joined else joined
    }

    companion object {
        /** The end of every document host: a reserved name that no resolver answers. */
        const val HOST_SUFFIX = ".doc.tasty.invalid"

        /** Where the app's own files are. */
        const val BUNDLED = "/a/"

        /** Where the files the app made for a page are ([DocPage.files]). */
        const val MADE = "/p/"

        /** Whether [name] can name a file the app made for a page: one path part, of a type it makes. */
        fun isMadeName(name: String): Boolean = BUNDLED_NAME.matches(name) && DocPolicy.madeType(name) != null

        /**
         * Where the links of a page are: `/l/<number>`, a number of the app's table of the page's
         * links (see [linkOf]). A tap on one comes to the app as a navigation the frame refused.
         */
        const val LINKS = "/l/"

        /** The address path of the link numbered [number]. */
        fun linkPath(number: Int): String {
            require(number >= 0) { "a link number counts up from 0" }
            return "$LINKS$number"
        }

        /** The scheme of [url], in lower case, or null when it has none or does not read as an address. */
        fun schemeOf(url: String): String? =
            try {
                URI(url).scheme?.lowercase(Locale.ROOT)
            } catch (_: URISyntaxException) {
                null
            }

        /** Whether [url] is an https address of a document's origin, of any generation or run. */
        fun isDocumentHost(url: String): Boolean =
            try {
                val uri = URI(url)
                uri.scheme.equals("https", ignoreCase = true) &&
                    uri.host?.lowercase(Locale.ROOT)?.endsWith(HOST_SUFFIX) == true
            } catch (_: URISyntaxException) {
                false
            }

        /**
         * Whether [url] is the icon request a WebView makes on its own after a page loads: `/favicon.ico` of
         * a document's origin, with nothing after it.
         */
        fun isFavicon(url: String): Boolean =
            try {
                val uri = URI(url)
                isDocumentHost(url) && uri.rawPath == FAVICON && uri.rawQuery == null
            } catch (_: URISyntaxException) {
                false
            }

        private const val ABSOLUTE = "/r"
        private const val HOME = "/h"
        private const val HTTPS_PORT = 443
        private const val FAVICON = "/favicon.ico"
        private val LINK_NUMBER = Regex("0|[1-9][0-9]{0,8}")
        private val BUNDLED_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
        private val RUN_LABEL = Regex("[a-z0-9]{1,40}")
        private const val RUN_LENGTH = 16
        private const val RUN_ALPHABET = "abcdefghijklmnopqrstuvwxyz234567"

        /**
         * The run of the app: random, made once per process. With the generation it names a
         * document's host, so a document of this run never gets the origin of one of an earlier
         * run, whose storage may be left on the disk.
         */
        val RUN: String = newRun()

        /** A new random run label: [RUN_LENGTH] letters and digits, 80 bits. */
        fun newRun(): String {
            val random = SecureRandom()
            return buildString { repeat(RUN_LENGTH) { append(RUN_ALPHABET[random.nextInt(RUN_ALPHABET.length)]) } }
        }

        /**
         * The address of the document at [documentPath] for [generation] of [run]. The path is
         * one the Explorer gives: a name at the end and no `.` or `..` part.
         */
        fun of(
            generation: Long,
            documentPath: String,
            run: String = RUN,
        ): DocAddress {
            require(generation >= 0) { "a generation counts up from 0" }
            require(RUN_LABEL.matches(run)) { "a run label is lower case letters and digits" }
            val parts = documentPath.split('/').filter { it.isNotEmpty() }
            require(parts.isNotEmpty() && !documentPath.endsWith('/')) { "a document path ends with its name" }
            require(parts.all(SftpPath::isEntryName)) { "a document path has no . or .. part" }
            return DocAddress(
                generation,
                documentPath,
                run,
                documentPath.startsWith('/'),
                parts.dropLast(1),
                parts.last(),
            )
        }

        /** [part] percent-encoded: every byte but the unreserved ones of RFC 3986. */
        fun encode(part: String): String =
            buildString {
                for (byte in part.toByteArray(Charsets.UTF_8)) {
                    val c = (byte.toInt() and 0xFF).toChar()
                    if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "-._~") {
                        append(c)
                    } else {
                        append('%').append(HEX[c.code shr 4]).append(HEX[c.code and 0xF])
                    }
                }
            }

        /** [part] with every byte percent-encoded in lower case: never the text [encode] gives, and the same name. */
        fun encodeWhole(part: String): String =
            buildString {
                for (byte in part.toByteArray(Charsets.UTF_8)) {
                    append("%%%02x".format(Locale.ROOT, byte.toInt() and 0xFF))
                }
            }

        /**
         * The parts of a percent-encoded path, decoded, or null when the path does not read as
         * one: a bad escape or one that is not UTF-8, a part that decodes to a separator (`/`,
         * `\`) or NUL or holds a raw `\`, and a `.` or `..` part. Empty parts (doubled separators)
         * are dropped.
         */
        fun decodePath(rawPath: String): List<String>? {
            if (!rawPath.startsWith('/')) return null
            val parts = mutableListOf<String>()
            for (raw in rawPath.split('/')) {
                if (raw.isEmpty()) continue
                if ('\\' in raw) return null
                val part = decode(raw) ?: return null
                if (part.any { it == '/' || it == '\\' || it == '\u0000' }) return null
                if (part == "." || part == "..") return null
                parts += part
            }
            return parts
        }

        /** [raw] percent-decoded, or null for a bad escape or one that is not UTF-8. */
        internal fun decode(raw: String): String? {
            val bytes = ByteArrayOutputStream(raw.length)
            var i = 0
            while (i < raw.length) {
                val c = raw[i]
                if (c == '%') {
                    if (i + 2 >= raw.length) return null
                    val high = Character.digit(raw[i + 1], 16)
                    val low = Character.digit(raw[i + 2], 16)
                    if (high < 0 || low < 0) return null
                    bytes.write(high shl 4 or low)
                    i += 3
                } else {
                    // A whole code point, which may be two chars.
                    val next = raw.offsetByCodePoints(i, 1)
                    val encoded = raw.substring(i, next).toByteArray(Charsets.UTF_8)
                    bytes.write(encoded, 0, encoded.size)
                    i = next
                }
            }
            val decoder =
                Charsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
            return try {
                decoder.decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
            } catch (_: CharacterCodingException) {
                null
            }
        }

        private const val HEX = "0123456789ABCDEF"
    }
}
