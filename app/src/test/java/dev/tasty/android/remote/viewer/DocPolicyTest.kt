package dev.tasty.android.remote.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DocPolicyTest {
    private fun directives(policy: String): Map<String, String> =
        policy.split("; ").associate { directive ->
            val space = directive.indexOf(' ')
            directive.substring(0, space) to directive.substring(space + 1)
        }

    @Test
    fun everyKindClosesTheNetworkFramesFormsWorkersAndBase() {
        for (kind in DocKind.entries) {
            val nonce = if (kind == DocKind.Diagram) DocPolicy.newNonce() else null
            val policy = directives(DocPolicy.contentSecurityPolicy(kind, nonce))
            for (name in listOf(
                "default-src",
                "connect-src",
                "media-src",
                "object-src",
                "frame-src",
                "child-src",
                "worker-src",
                "manifest-src",
                "form-action",
                "base-uri",
            )) {
                assertEquals("$kind $name", "'none'", policy[name])
            }
            assertEquals("'self'", policy["img-src"])
            assertEquals("'self'", policy["font-src"])
        }
    }

    @Test
    fun onlyADiagramRunsScriptsAndOnlyThoseWithItsNonce() {
        val nonce = DocPolicy.newNonce()
        assertEquals(
            "'nonce-$nonce'",
            directives(DocPolicy.contentSecurityPolicy(DocKind.Diagram, nonce))["script-src"],
        )
        for (kind in listOf(DocKind.Markdown, DocKind.Html, DocKind.Svg)) {
            assertEquals("$kind", "'none'", directives(DocPolicy.contentSecurityPolicy(kind, null))["script-src"])
        }
        assertThrows(IllegalArgumentException::class.java) { DocPolicy.contentSecurityPolicy(DocKind.Diagram, null) }
    }

    @Test
    fun onlyHtmlKeepsItsInlineStyles() {
        assertEquals(
            "'self' 'unsafe-inline'",
            directives(DocPolicy.contentSecurityPolicy(DocKind.Html, null))["style-src"],
        )
        assertEquals("'self'", directives(DocPolicy.contentSecurityPolicy(DocKind.Svg, null))["style-src"])
        assertEquals("'self'", directives(DocPolicy.contentSecurityPolicy(DocKind.Markdown, null))["style-src"])
        assertEquals(
            "'self'",
            directives(DocPolicy.contentSecurityPolicy(DocKind.Diagram, DocPolicy.newNonce()))["style-src"],
        )
    }

    @Test
    fun everyAnswerIsNotCachedItsTypeIsNotGuessedAndNoNameIsLookedUpAhead() {
        val closed = DocPolicy.closedHeaders()
        for (headers in listOf(DocPolicy.headers(DocKind.Html, null), closed)) {
            assertEquals("no-store", headers["Cache-Control"])
            assertEquals("nosniff", headers["X-Content-Type-Options"])
            assertEquals("no-referrer", headers["Referrer-Policy"])
            assertEquals("off", headers["X-DNS-Prefetch-Control"])
        }
        assertEquals(
            DocPolicy.contentSecurityPolicy(DocKind.Html, null),
            DocPolicy.headers(DocKind.Html, null)["Content-Security-Policy"],
        )
        assertEquals("default-src 'none'", closed["Content-Security-Policy"])
    }

    @Test
    fun noncesAreNewEachTimeAndFitThePolicy() {
        val first = DocPolicy.newNonce()
        assertNotEquals(first, DocPolicy.newNonce())
        assertTrue(DocPolicy.isNonce(first))
        assertFalse(DocPolicy.isNonce("short"))
        assertFalse(DocPolicy.isNonce("abcdefghijklmnop' 'unsafe-inline"))
        assertFalse(DocPolicy.isNonce("abcdefghijklmnop;q"))
    }

    @Test
    fun aPageCarriesANonceOnlyWhenItIsADiagram() {
        val nonce = DocPolicy.newNonce()
        DocPage(DocKind.Diagram, "/a.md", "", nonce)
        DocPage(DocKind.Markdown, "/a.md", "")
        DocPage(DocKind.Html, "/a.html", "")
        assertThrows(IllegalArgumentException::class.java) { DocPage(DocKind.Diagram, "/a.md", "") }
        assertThrows(IllegalArgumentException::class.java) { DocPage(DocKind.Markdown, "/a.md", "", nonce) }
        assertThrows(IllegalArgumentException::class.java) { DocPage(DocKind.Svg, "/a.svg", "", nonce) }
        assertThrows(
            IllegalArgumentException::class.java,
        ) { DocPage(DocKind.Diagram, "/a.md", "", "x'; script-src *") }
    }

    @Test
    fun theTypeComesFromTheExtension() {
        assertEquals(ResourceType(ResourceKind.Image, "image/jpeg"), DocPolicy.resourceType("a.JPG", DocKind.Html))
        assertEquals(ResourceType(ResourceKind.Font, "font/ttf"), DocPolicy.resourceType("a.ttf", DocKind.Html))
        assertNull(DocPolicy.resourceType("a.js", DocKind.Html))
        assertEquals(ResourceType(ResourceKind.Script, "text/javascript"), DocPolicy.bundledType("a.js"))
        assertNull(DocPolicy.resourceType("a.html", DocKind.Html))
        // A Markdown page's styles are the app's only.
        assertNull(DocPolicy.resourceType("a.css", DocKind.Markdown))
        assertEquals(ResourceType(ResourceKind.Style, "text/css"), DocPolicy.resourceType("a.css", DocKind.Html))
        assertNull(DocPolicy.bundledType("a.html"))
        // The WebView draws no TIFF: the app answers it as PNG.
        for (name in listOf("a.tif", "a.TIFF")) {
            assertEquals(
                ResourceType(ResourceKind.Image, "image/png", toPng = true),
                DocPolicy.resourceType(name, DocKind.Html),
            )
        }
        assertEquals(false, DocPolicy.resourceType("a.png", DocKind.Html)?.toPng)
    }

    @Test
    fun onlyAnImageMayBeAnsweredAsAnotherImageType() {
        val png = ResourceType(ResourceKind.Image, "image/png")
        val css = ResourceType(ResourceKind.Style, "text/css")
        assertEquals("image/png", DocPolicy.answeredType(png, null))
        // A placeholder in place of a PNG keeps its own type.
        assertEquals("image/svg+xml", DocPolicy.answeredType(png, "image/svg+xml"))
        // Nothing but an image type, and nothing but in place of an image.
        assertEquals("image/png", DocPolicy.answeredType(png, "text/html"))
        assertEquals("text/css", DocPolicy.answeredType(css, "image/svg+xml"))
        assertEquals("text/css", DocPolicy.answeredType(css, "text/html"))
    }
}
