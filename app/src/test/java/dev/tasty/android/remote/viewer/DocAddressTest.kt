package dev.tasty.android.remote.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DocAddressTest {
    private val png = ResourceType(ResourceKind.Image, "image/png")

    private fun DocAddress.get(
        path: String,
        mainFrame: Boolean = false,
        kind: DocKind = DocKind.Html,
    ): DocRoute = route("GET", origin + path, mainFrame, kind)

    @Test
    fun eachGenerationHasItsOwnOrigin() {
        val first = DocAddress.of(1, "/home/dev/a.md", RUN)
        val second = DocAddress.of(2, "/home/dev/a.md", RUN)
        assertEquals("https://g1-test.doc.tasty.invalid", first.origin)
        assertNotEquals(first.origin, second.origin)
        assertEquals("https://g1-test.doc.tasty.invalid/r/home/dev/a.md", first.documentUrl)
    }

    @Test
    fun eachRunOfTheAppHasItsOwnOrigins() {
        val runs = List(RUNS) { DocAddress.newRun() }
        assertEquals(RUNS, runs.toSet().size)
        for (run in runs + DocAddress.RUN) assertTrue(run, Regex("[a-z2-7]{16}").matches(run))
        // The same generation of two runs (an earlier run's storage may be on the disk) is not one origin.
        assertNotEquals(
            DocAddress.of(1, "/home/dev/a.md", runs[0]).origin,
            DocAddress.of(1, "/home/dev/a.md", runs[1]).origin,
        )
        assertEquals("https://g1-${DocAddress.RUN}.doc.tasty.invalid", DocAddress.of(1, "/home/dev/a.md").origin)
        for (bad in listOf("", "Upper", "a-b", "a.b", "x".repeat(41))) {
            assertThrows(bad, IllegalArgumentException::class.java) { DocAddress.of(1, "/home/dev/a.md", bad) }
        }
    }

    @Test
    fun theDocumentPathIsEncodedPartByPart() {
        assertEquals("/r/C%3A/my%20docs/%ED%95%9C.md", DocAddress.of(0, "/C:/my docs/한.md", RUN).documentUrlPath)
        assertEquals("/h/notes/a.md", DocAddress.of(0, "notes/a.md", RUN).documentUrlPath)
        assertEquals("/h/a.md", DocAddress.of(0, "a.md", RUN).documentUrlPath)
        assertEquals("/r/a%25b%3F%23.md", DocAddress.of(0, "/a%b?#.md", RUN).documentUrlPath)
    }

    @Test
    fun aDocumentPathWithDotPartsOrNoNameIsNotTaken() {
        for (path in listOf("", "/", "/home/", "/home/../a.md", "./a.md", "/home/./a.md")) {
            assertThrows(path, IllegalArgumentException::class.java) { DocAddress.of(0, path) }
        }
    }

    @Test
    fun onlyTheStartedNavigationIsTheDocument() {
        val address = DocAddress.of(3, "/home/dev/a.md", RUN)
        assertEquals(DocRoute.Document, address.get(address.documentUrlPath, mainFrame = true))
        assertEquals(DocRoute.Refused(Refusal.Navigation), address.get("/r/home/dev/b.md", mainFrame = true))
        assertEquals(
            DocRoute.Refused(Refusal.Navigation),
            address.get(address.documentUrlPath + "?x=1", mainFrame = true),
        )
        assertEquals(DocRoute.Refused(Refusal.Navigation), address.get("/r/home/dev/pic.png", mainFrame = true))
        assertEquals(DocRoute.Refused(Refusal.Navigation), address.get("/a/doc.css", mainFrame = true))
    }

    @Test
    fun anAddressThePageGivesNamesTheResourceItReads() {
        val address = DocAddress.of(1, "/home/dev/docs/a.md", RUN)
        val md = DocKind.Markdown
        assertEquals("/home/dev/docs/shots/a b.png", address.resourcePathOf("./shots/a%20b.png", md))
        assertEquals("/home/dev/docs/b.png", address.resourcePathOf(" b.png?x=1#y ", md))
        assertEquals("/home/dev/docs/shots/c.png", address.resourcePathOf("shots\\c.png", md))
        assertEquals("/home/dev/docs/s/t.png", address.resourcePathOf("s/\tt.png", md))
        assertEquals("/home/dev/docs/한.png", address.resourcePathOf("한.png", md))
        for (none in listOf("../b.png", "/b.png", "https://example.com/b.png", "a b.png", "notes.md", "%zz.png")) {
            assertEquals(none, null, address.resourcePathOf(none, md))
        }
        val home = DocAddress.of(1, "notes/a.md", RUN)
        assertEquals("notes/b.png", home.resourcePathOf("b.png", md))
    }

    @Test
    fun resourcesAreReadFromTheDocumentFolderAndBelow() {
        val address = DocAddress.of(1, "/home/dev/docs/a.md", RUN)
        assertEquals(DocRoute.Resource("/home/dev/docs/pic.png", png), address.get("/r/home/dev/docs/pic.png"))
        assertEquals(
            DocRoute.Resource("/home/dev/docs/img/x y.png", png),
            address.get("/r/home/dev/docs/img/x%20y.png"),
        )
        assertEquals(DocRoute.Resource("/home/dev/docs/img/p.png", png), address.get("/r/home/dev/docs//img/p.png"))
        assertEquals(DocRoute.Resource("/home/dev/docs/p.png", png), address.get("/r/home/dev/docs/p.png?v=2"))
        val home = DocAddress.of(1, "notes/a.md", RUN)
        assertEquals(DocRoute.Resource("notes/p.png", png), home.get("/h/notes/p.png"))
        val top = DocAddress.of(1, "a.md", RUN)
        assertEquals(DocRoute.Resource("p.png", png), top.get("/h/p.png"))
        val windows = DocAddress.of(1, "/C:/docs/a.md", RUN)
        assertEquals(DocRoute.Resource("/C:/docs/p.png", png), windows.get("/r/C:/docs/p.png"))
        assertEquals(DocRoute.Resource("/C:/docs/p.png", png), windows.get("/r/C%3A/docs/p.png"))
    }

    @Test
    fun aPathOutsideTheFolderIsRefused() {
        val address = DocAddress.of(1, "/home/dev/docs/a.md", RUN)
        val outside = DocRoute.Refused(Refusal.OutsideFolder)
        assertEquals(outside, address.get("/r/home/dev/pic.png"))
        assertEquals(outside, address.get("/r/home/dev/docsx/pic.png"))
        assertEquals(outside, address.get("/r/home/dev/doc/pic.png"))
        assertEquals(outside, address.get("/h/home/dev/docs/pic.png"))
        assertEquals(outside, address.get("/pic.png"))
        assertEquals(outside, address.get("/r/home/dev/docs"))
        assertEquals(outside, address.get("/r/home/dev/docs/"))
        assertEquals(outside, address.get("/a/"))
        assertEquals(outside, address.get("/a/x/doc.css"))
    }

    @Test
    fun aPathThatDoesNotReadAsOneIsRefused() {
        val address = DocAddress.of(1, "/home/dev/a.md", RUN)
        val bad = DocRoute.Refused(Refusal.BadPath)
        for (path in listOf(
            "/r/home/dev/..%2Fsecret.png",
            "/r/home/dev/x%2Fy.png",
            "/r/home/dev/x%5Cy.png",
            "/r/home/dev/x%00.png",
            "/r/home/dev/%2E%2E/p.png",
            "/r/home/dev/%2e/p.png",
            "/r/home/dev/%zz.png",
            "/r/home/dev/%4.png",
            "/r/home/dev/%C3.png",
            "/r/home/dev/%FF.png",
        )) {
            assertEquals(path, bad, address.get(path))
        }
        val spaced = "https://g1-test.doc.tasty.invalid/r/home/dev/a b.png"
        assertEquals(bad, address.route("GET", spaced, false, DocKind.Html))
    }

    @Test
    fun anotherOriginIsRefused() {
        val address = DocAddress.of(4, "/home/dev/a.md", RUN)
        val other = DocRoute.Refused(Refusal.OtherOrigin)
        for (url in listOf(
            "http://g4-test.doc.tasty.invalid/r/home/dev/p.png",
            "https://g5-test.doc.tasty.invalid/r/home/dev/p.png",
            "https://g4-test.doc.tasty.invalid:8443/r/home/dev/p.png",
            "https://user@g4-test.doc.tasty.invalid/r/home/dev/p.png",
            "https://127.0.0.1/r/home/dev/p.png",
            "file:///android_asset/viewer/doc.css",
            "content://settings/system",
            "data:image/png;base64,AAAA",
            "blob:https://g4-test.doc.tasty.invalid/1234",
            "wss://g4-test.doc.tasty.invalid/r/home/dev/p.png",
        )) {
            assertEquals(url, other, address.route("GET", url, false, DocKind.Html))
            assertEquals(url, other, address.route("GET", url, true, DocKind.Html))
        }
        val upper = "HTTPS://G4-TEST.DOC.TASTY.INVALID:443/r/home/dev/p.png"
        assertEquals(DocRoute.Resource("/home/dev/p.png", png), address.route("GET", upper, false, DocKind.Html))
    }

    @Test
    fun onlyGetIsAnswered() {
        val address = DocAddress.of(1, "/home/dev/a.md", RUN)
        assertEquals(
            DocRoute.Refused(Refusal.NotGet),
            address.route("POST", address.origin + "/r/home/dev/p.png", false, DocKind.Html),
        )
        assertEquals(DocRoute.Refused(Refusal.NotGet), address.route("POST", address.documentUrl, true, DocKind.Html))
    }

    @Test
    fun onlyImagesStylesAndFontsComeFromTheFolder() {
        val address = DocAddress.of(1, "/home/dev/a.md", RUN)
        for (name in listOf(
            "b.md",
            "c.html",
            "s.js",
            "s.mjs",
            "x",
            "x.",
            ".png",
            "d.json",
            "t.txt",
            "v.mp4",
        )) {
            assertEquals(name, DocRoute.Refused(Refusal.Type), address.get("/r/home/dev/" + DocAddress.encode(name)))
        }
        assertEquals(
            DocRoute.Resource("/home/dev/a.svg", ResourceType(ResourceKind.Image, "image/svg+xml")),
            address.get("/r/home/dev/a.svg"),
        )
        assertEquals(
            DocRoute.Resource("/home/dev/S.CSS", ResourceType(ResourceKind.Style, "text/css")),
            address.get("/r/home/dev/S.CSS"),
        )
        val font = ResourceType(ResourceKind.Font, "font/woff2")
        assertEquals(DocRoute.Resource("/home/dev/f.woff2", font), address.get("/r/home/dev/f.woff2"))
        // A TIFF is asked for like any image; the app answers it as PNG.
        val tiff = ResourceType(ResourceKind.Image, "image/png", toPng = true)
        assertEquals(DocRoute.Resource("/home/dev/x.tiff", tiff), address.get("/r/home/dev/x.tiff"))
        assertEquals(DocRoute.Resource("/home/dev/x.TIF", tiff), address.get("/r/home/dev/x.TIF"))
    }

    @Test
    fun aMarkdownPageTakesNoStyleSheetFromTheFolder() {
        val address = DocAddress.of(1, "/home/dev/a.md", RUN)
        val css = ResourceType(ResourceKind.Style, "text/css")
        assertEquals(DocRoute.Refused(Refusal.Type), address.get("/r/home/dev/s.css", kind = DocKind.Markdown))
        for (kind in listOf(DocKind.Diagram, DocKind.Html, DocKind.Svg)) {
            assertEquals(
                kind.name,
                DocRoute.Resource("/home/dev/s.css", css),
                address.get("/r/home/dev/s.css", kind = kind),
            )
        }
        // Its own images and fonts still come from the folder, and the app's style from the app.
        assertEquals(
            DocRoute.Resource("/home/dev/p.png", png),
            address.get("/r/home/dev/p.png", kind = DocKind.Markdown),
        )
        val font = ResourceType(ResourceKind.Font, "font/woff2")
        assertEquals(
            DocRoute.Resource("/home/dev/f.woff2", font),
            address.get("/r/home/dev/f.woff2", kind = DocKind.Markdown),
        )
        assertEquals(DocRoute.Bundled("doc.css", css), address.get("/a/doc.css", kind = DocKind.Markdown))
    }

    @Test
    fun theAppsOwnFilesHaveTheirOwnPath() {
        val address = DocAddress.of(1, "/home/dev/a.md", RUN)
        assertEquals(
            DocRoute.Bundled("doc.css", ResourceType(ResourceKind.Style, "text/css")),
            address.get("/a/doc.css"),
        )
        assertEquals(
            DocRoute.Bundled("k.js", ResourceType(ResourceKind.Script, "text/javascript")),
            address.get("/a/k.js"),
        )
        assertEquals(DocRoute.Refused(Refusal.Type), address.get("/a/page.html"))
        assertEquals(DocRoute.Refused(Refusal.BadPath), address.get("/a/.doc.css"))
        assertEquals(DocRoute.Refused(Refusal.BadPath), address.get("/a/d%20c.css"))
    }

    @Test
    fun theFilesTheAppMadeForThePageHaveTheirOwnPath() {
        val address = DocAddress.of(1, "/home/dev/docs/README.md", RUN)
        val svg = ResourceType(ResourceKind.Image, "image/svg+xml")
        val css = ResourceType(ResourceKind.Style, "text/css")
        assertEquals(DocRoute.Made("d0.svg", svg), address.get("/p/d0.svg"))
        // A style the app made is taken by a Markdown page too.
        assertEquals(DocRoute.Made("math.css", css), address.get("/p/math.css", kind = DocKind.Markdown))
        assertEquals(DocRoute.Refused(Refusal.Type), address.get("/p/run.js"))
        assertEquals(DocRoute.Refused(Refusal.Type), address.get("/p/font.woff2"))
        assertEquals(DocRoute.Refused(Refusal.OutsideFolder), address.get("/p/a/d0.svg"))
        assertEquals(DocRoute.Refused(Refusal.OutsideFolder), address.get("/p/"))
        assertEquals(DocRoute.Refused(Refusal.BadPath), address.get("/p/.d0.svg"))
        assertTrue(DocAddress.isMadeName("d0.svg"))
        for (name in listOf("", "a/b.svg", "../d0.svg", "d 0.svg", "x.js", "x.html", "x")) {
            assertFalse(name, DocAddress.isMadeName(name))
        }
        val files = mapOf("d0.svg" to byteArrayOf(1))
        DocPage(DocKind.Markdown, "/home/dev/docs/README.md", "", files = files)
        assertThrows(IllegalArgumentException::class.java) {
            DocPage(DocKind.Markdown, "/home/dev/docs/README.md", "", files = mapOf("x.js" to byteArrayOf(1)))
        }
    }

    @Test
    fun decodingKeepsTheNamesAsTheyAre() {
        assertEquals(listOf("a b", "한", "c~d"), DocAddress.decodePath("/a%20b/%ED%95%9C/c~d"))
        assertEquals(emptyList<String>(), DocAddress.decodePath("/"))
        assertNull(DocAddress.decodePath("a/b"))
        assertNull(DocAddress.decodePath("/a\\b"))
    }

    @Test
    fun aLinkOfThePageIsKnownByItsNumber() {
        val address = DocAddress.of(3, "/home/dev/docs/README.md", RUN)
        assertEquals("/l/7", DocAddress.linkPath(7))
        assertEquals(0, address.linkOf(address.origin + "/l/0"))
        assertEquals(7, address.linkOf(address.origin + DocAddress.linkPath(7)))
        assertEquals(7, address.linkOf("HTTPS://G3-TEST.DOC.TASTY.INVALID:443/l/7"))
        assertThrows(IllegalArgumentException::class.java) { DocAddress.linkPath(-1) }
        for (url in listOf(
            // Another origin, another generation, not a link path.
            "https://example.com/l/7",
            DocAddress.of(4, "/home/dev/docs/README.md", RUN).origin + "/l/7",
            address.origin + "/l/",
            address.origin + "/l/07",
            address.origin + "/l/-1",
            address.origin + "/l/7/x",
            address.origin + "/l/7?x=1",
            address.origin + "/l/7#part",
            address.origin + "/l/9999999999",
            address.origin + "/a/7",
            "not an address",
        )) {
            assertNull(url, address.linkOf(url))
        }
    }

    @Test
    fun anAddressOfTheOriginGivesItsRemotePath() {
        val address = DocAddress.of(3, "/home/dev/docs/README.md", RUN)
        assertEquals("/home/dev/docs/README.md", address.remotePathOf(address.documentUrl))
        assertEquals("/home/dev/docs/README.md", address.remotePathOf(address.documentUrl + "?q=1#part"))
        assertEquals("/home/dev/docs/other.md", address.remotePathOf(address.origin + "/r/home/dev/docs/other.md#x"))
        assertEquals("/etc/my file", address.remotePathOf(address.origin + "/r/etc/my%20file"))
        val home = DocAddress.of(3, "notes/a.md", RUN)
        assertEquals("notes/b.md", home.remotePathOf(home.origin + "/h/notes/b.md"))
        for (url in listOf(
            "https://example.com/r/home/dev/a.md",
            address.origin + "/a/doc.css",
            address.origin + "/l/1",
            address.origin + "/h/notes/a.md",
            address.origin + "/r",
            address.origin + "/r/home/%2e%2e/etc",
            address.origin + "/r/home/a%2Fb",
        )) {
            assertNull(url, address.remotePathOf(url))
        }
    }

    @Test
    fun theAddressHelpersReadTheSchemeAndTheHost() {
        assertEquals("https", DocAddress.schemeOf("HTTPS://example.com/"))
        assertEquals("javascript", DocAddress.schemeOf("javascript:alert(1)"))
        assertNull(DocAddress.schemeOf("relative/path"))
        assertNull(DocAddress.schemeOf("a b:c"))
        val origin = DocAddress.of(9, "/a.md", RUN).origin
        assertTrue(DocAddress.isDocumentHost("$origin/x.png"))
        assertTrue(DocAddress.isDocumentHost("https://G1-OTHER.DOC.TASTY.INVALID/"))
        assertFalse(DocAddress.isDocumentHost("http://g1-test.doc.tasty.invalid/"))
        assertFalse(DocAddress.isDocumentHost("https://doc.tasty.invalid.example.com/"))
        assertTrue(DocAddress.isFavicon("$origin/favicon.ico"))
        assertFalse(DocAddress.isFavicon("$origin/favicon.ico?x"))
        assertFalse(DocAddress.isFavicon("$origin/r/favicon.ico"))
        assertFalse(DocAddress.isFavicon("https://example.com/favicon.ico"))
    }

    private companion object {
        /** The run label of the addresses of these tests. */
        const val RUN = "test"
        const val RUNS = 8
    }
}
