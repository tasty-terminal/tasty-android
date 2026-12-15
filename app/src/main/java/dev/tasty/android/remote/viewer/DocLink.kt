package dev.tasty.android.remote.viewer

import dev.tasty.android.remote.files.SftpPath
import java.util.Locale

/**
 * What a link of a document leads to, as far as its text tells: everything but what a path of the
 * remote is. The classes say nothing of the link in their text, which stays out of logs.
 */
sealed interface DocLink {
    /** A place in the document, with no path: the element whose id is [name], or the top when null. */
    class Place(
        val name: String?,
    ) : DocLink

    /** A path that is the document's own: the element whose id is [name], or the top when null. */
    class Self(
        val name: String?,
    ) : DocLink

    /** An address for the browser. */
    class Web(
        val address: String,
    ) : DocLink

    /** A mail address, a phone number or a message, for the device's app. */
    class App(
        val address: String,
    ) : DocLink

    /** Anything else: the app neither opens nor runs it. */
    data object Other : DocLink

    /** Another path of the same remote, with the [name] of a place in it when the link gives one. */
    class Remote(
        val path: String,
        val name: String?,
    ) : DocLink

    companion object {
        private val SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")
        private val WEB = setOf("http", "https")
        private val APP = setOf("mailto", "tel", "sms")

        /**
         * Reads the link [text] of the document at [documentPath]. The text is read as a WebView
         * reads an address: without the controls and spaces at either end, without a tab or
         * newline inside, and with `\` in a path read as `/`. A path starts at the document's
         * folder, or at the root when it starts with `/`; a query after it is left out.
         */
        fun of(
            text: String,
            documentPath: String,
        ): DocLink {
            val read = text.trim { it <= ' ' }.filterNot { it == '\t' || it == '\n' || it == '\r' }
            val scheme =
                SCHEME
                    .find(read)
                    ?.groupValues
                    ?.get(1)
                    ?.lowercase(Locale.ROOT)
            if (scheme != null) {
                return when (scheme) {
                    in WEB -> Web(read)
                    in APP -> App(read)
                    else -> Other
                }
            }
            val name = read.substringAfter('#', "").ifEmpty { null }?.let { DocAddress.decode(it) ?: it }
            val before = read.substringBefore('#')
            if (before.isEmpty() && '#' in read) return Place(name)
            val path = before.substringBefore('?').replace('\\', '/')
            if (path.startsWith("//")) return Web("https:$read")
            if (path.isEmpty()) return Self(name)
            val parts = resolve(path, documentPath) ?: return Other
            val absolute = path.startsWith('/') || documentPath.startsWith('/')
            val own = documentPath.split('/').filter { it.isNotEmpty() }
            if (parts == own && absolute == documentPath.startsWith('/')) return Self(name)
            return Remote((if (absolute) SftpPath.ROOT else "") + parts.joinToString("/"), name)
        }

        /**
         * The names [path] leads through, read from the folder of [documentPath]; null when it
         * leaves the home folder or names it, which only the server can place.
         */
        private fun resolve(
            path: String,
            documentPath: String,
        ): List<String>? {
            val rooted = path.startsWith('/')
            val parts = mutableListOf<String>()
            if (!rooted) parts += documentPath.split('/').filter { it.isNotEmpty() }.dropLast(1)
            val absolute = rooted || documentPath.startsWith('/')
            for (raw in path.split('/')) {
                // A part that does not decode to one name is the name itself.
                val part = DocAddress.decode(raw)?.takeIf { '/' !in it && '\u0000' !in it } ?: raw
                if (part.isEmpty() || part == ".") continue
                if (part != "..") {
                    parts += part
                } else if (parts.isNotEmpty()) {
                    parts.removeAt(parts.lastIndex)
                } else if (!absolute) {
                    return null
                }
            }
            return parts.takeIf { absolute || it.isNotEmpty() }
        }
    }
}
