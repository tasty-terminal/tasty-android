package dev.tasty.android.remote.files

/**
 * The file formats the app's viewers are for, and the extensions that name them. The table is the
 * one of the official plugins' handlers that open a file (`open_surface`), all matched by extension:
 * Markdown and Image from tasty-official-plugins `4c80e96`, HTML and SVG from the HTML Viewer's
 * detectors in tasty `72c036b` (`default-file-format.toml`). A format is added to the table only
 * together with a viewer that opens it.
 */
enum class FileFormat(
    /** The extensions, in ASCII lower case. */
    val extensions: Set<String>,
) {
    Markdown(setOf("md", "markdown")),
    Png(setOf("png")),
    Jpeg(setOf("jpg", "jpeg")),
    Gif(setOf("gif")),
    Webp(setOf("webp")),
    Bmp(setOf("bmp")),
    Ico(setOf("ico")),
    Tiff(setOf("tiff", "tif")),
    Html(setOf("html", "htm")),
    Svg(setOf("svg")),
    ;

    companion object {
        private val byExtension: Map<String, FileFormat> =
            entries.flatMap { format -> format.extensions.map { it to format } }.toMap()

        /** The format [name] (a file name, not a path) names by its extension, or null for none. */
        fun of(name: String): FileFormat? = extensionOf(name)?.let { byExtension[asciiLowerCase(it)] }

        /**
         * The extension of [name] as the desktop's file format rules read it (Rust's
         * `Path::extension`): the text after the last dot, none when there is no dot or the only
         * dot starts the name (`.md`), and empty for a name that ends with a dot.
         */
        fun extensionOf(name: String): String? {
            if (name.isEmpty() || name == "..") return null
            val dot = name.lastIndexOf('.')
            if (dot <= 0) return null
            return name.substring(dot + 1)
        }

        /** Lower case for the ASCII letters only, as the desktop compares extensions. */
        private fun asciiLowerCase(text: String): String =
            buildString(text.length) {
                for (c in text) append(if (c in 'A'..'Z') c + ('a' - 'A') else c)
            }
    }
}

/** What opens a file: the viewer of its format, or none yet. */
sealed interface Viewer {
    /** The image viewer, with the decoder that opens this format. */
    data class Image(
        val format: FileFormat,
        val decoder: ImageDecoderKind,
    ) : Viewer

    /**
     * The document viewer: Markdown, HTML and SVG, received whole with the size limit of a
     * document body ([SizeLimit.DOCUMENT]) and shown in a web frame.
     */
    data class Document(
        val format: FileFormat,
    ) : Viewer

    /**
     * No viewer: [format] is null for a name the table does not know, and set for a format of the
     * table that no viewer of this build opens yet.
     */
    data class None(
        val format: FileFormat?,
    ) : Viewer
}

/** Which decoder turns an image file into pixels. */
enum class ImageDecoderKind {
    /** Android's `ImageDecoder`. */
    Platform,

    /** The app's own decoder, for a format the platform's does not open. */
    App,
}

/**
 * Picks the viewer of a file by its name. A link is judged by its own name, not by its target's:
 * the name is what the list shows, and the file is read through the link.
 *
 * Markdown, HTML and SVG open in the document viewer, which reads the body through
 * [RemoteFiles.receive] with [ReadMode.Pieces]: it hands over the bytes it received and keeps no
 * reader open.
 */
object ViewerDispatch {
    /** The size limit of the viewer of a file named [name]. */
    fun limitOf(name: String): SizeLimit =
        if (viewerOf(name) is Viewer.Document) SizeLimit.DOCUMENT else SizeLimit.IMAGE

    /** The viewer of a file named [name]. */
    fun viewerOf(name: String): Viewer =
        when (val format = FileFormat.of(name)) {
            null -> Viewer.None(null)
            FileFormat.Png -> Viewer.Image(format, ImageDecoderKind.Platform)
            FileFormat.Jpeg -> Viewer.Image(format, ImageDecoderKind.Platform)
            FileFormat.Gif -> Viewer.Image(format, ImageDecoderKind.Platform)
            FileFormat.Webp -> Viewer.Image(format, ImageDecoderKind.Platform)
            FileFormat.Bmp -> Viewer.Image(format, ImageDecoderKind.Platform)
            FileFormat.Ico -> Viewer.Image(format, ImageDecoderKind.Platform)
            FileFormat.Tiff -> Viewer.Image(format, ImageDecoderKind.App)
            FileFormat.Markdown -> Viewer.Document(format)
            FileFormat.Html -> Viewer.Document(format)
            FileFormat.Svg -> Viewer.Document(format)
        }
}
