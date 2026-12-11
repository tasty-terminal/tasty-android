package dev.tasty.android.remote.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileFormatTest {
    @Test
    fun theExtensionIsWhatRustsPathExtensionGives() {
        assertEquals("png", FileFormat.extensionOf("a.png"))
        assertEquals("gz", FileFormat.extensionOf("a.tar.gz"))
        assertEquals("", FileFormat.extensionOf("a."))
        assertEquals("md", FileFormat.extensionOf("..md"))
        assertNull(FileFormat.extensionOf(".md"))
        assertNull(FileFormat.extensionOf("README"))
        assertNull(FileFormat.extensionOf(".."))
        assertNull(FileFormat.extensionOf("."))
        assertNull(FileFormat.extensionOf(""))
    }

    @Test
    fun everyExtensionOfTheTable() {
        val table =
            mapOf(
                "md" to FileFormat.Markdown,
                "markdown" to FileFormat.Markdown,
                "png" to FileFormat.Png,
                "jpg" to FileFormat.Jpeg,
                "jpeg" to FileFormat.Jpeg,
                "gif" to FileFormat.Gif,
                "webp" to FileFormat.Webp,
                "bmp" to FileFormat.Bmp,
                "ico" to FileFormat.Ico,
                "tiff" to FileFormat.Tiff,
                "tif" to FileFormat.Tiff,
                "html" to FileFormat.Html,
                "htm" to FileFormat.Html,
                "svg" to FileFormat.Svg,
            )
        assertEquals(table.keys, FileFormat.entries.flatMap { it.extensions }.toSet())
        for ((extension, format) in table) assertEquals(extension, format, FileFormat.of("name.$extension"))
    }

    @Test
    fun caseIsIgnoredForAsciiLettersOnly() {
        assertEquals(FileFormat.Png, FileFormat.of("A.PNG"))
        assertEquals(FileFormat.Jpeg, FileFormat.of("photo.JpEg"))
        // A capital I with a dot (U+0130) is not an ASCII letter, so "TİF" is not "tif".
        assertNull(FileFormat.of("a.TİF"))
        assertNull(FileFormat.of("a.png "))
    }

    @Test
    fun namesWithNoFormat() {
        for (name in listOf(".md", "Makefile", "a.txt", "a.", "a.png.bak", "png")) {
            assertNull(name, FileFormat.of(name))
            assertEquals(name, Viewer.None(null), ViewerDispatch.viewerOf(name))
        }
    }

    @Test
    fun imagesGoToTheImageViewerAndDocumentsToTheDocumentViewer() {
        val platform =
            setOf(FileFormat.Png, FileFormat.Jpeg, FileFormat.Gif, FileFormat.Webp, FileFormat.Bmp, FileFormat.Ico)
        for (format in FileFormat.entries) {
            val viewer = ViewerDispatch.viewerOf("a.${format.extensions.first()}")
            val expected =
                when (format) {
                    FileFormat.Markdown, FileFormat.Html, FileFormat.Svg -> Viewer.Document(format)
                    FileFormat.Tiff -> Viewer.Image(format, ImageDecoderKind.App)
                    else -> Viewer.Image(format, ImageDecoderKind.Platform)
                }
            assertEquals("$format", expected, viewer)
            if (format in platform) assertEquals(Viewer.Image(format, ImageDecoderKind.Platform), viewer)
        }
    }

    @Test
    fun aLinkIsJudgedByItsOwnName() {
        // The listing gives the link's name; the viewer is of that name, whatever it points to.
        assertEquals(Viewer.Image(FileFormat.Png, ImageDecoderKind.Platform), ViewerDispatch.viewerOf("logo.png"))
        assertEquals(Viewer.None(null), ViewerDispatch.viewerOf("logo"))
    }
}
