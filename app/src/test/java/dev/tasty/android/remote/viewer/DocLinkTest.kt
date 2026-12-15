package dev.tasty.android.remote.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** What a link of a document leads to, as its text tells. */
class DocLinkTest {
    /** The link as one line: its kind and what it holds. */
    private fun read(
        text: String,
        document: String = DOCUMENT,
    ): String =
        when (val link = DocLink.of(text, document)) {
            is DocLink.Place -> "place ${link.name}"
            is DocLink.Self -> "self ${link.name}"
            is DocLink.Web -> "web ${link.address}"
            is DocLink.App -> "app ${link.address}"
            is DocLink.Other -> "other"
            is DocLink.Remote -> "remote ${link.path} ${link.name}"
        }

    @Test
    fun aFragmentAloneIsAPlaceOfTheDocument() {
        assertEquals("place settings", read("#settings"))
        assertEquals("place null", read("#"))
        assertEquals("place 설정", read("#%EC%84%A4%EC%A0%95"))
        assertEquals("place 설정", read("#설정"))
        // A bad escape is the name itself.
        assertEquals("place 100%", read("#100%"))
    }

    @Test
    fun aPathToTheDocumentIsTheDocument() {
        assertEquals("self settings", read("./README.md#settings"))
        assertEquals("self null", read("README.md"))
        assertEquals("self null", read("README.md#"))
        assertEquals("self null", read("/home/dev/work/README.md"))
        assertEquals("self null", read("../work/README.md?plain=1"))
        assertEquals("self null", read(""))
        assertEquals("self null", read("a.md", "a.md"))
    }

    @Test
    fun schemesTellTheBrowserTheAppsAndTheRest() {
        assertEquals("web https://example.com/a#b", read("https://example.com/a#b"))
        assertEquals("web HTTP://example.com", read("HTTP://example.com"))
        assertEquals("web https://example.com/a?b#c", read("//example.com/a?b#c"))
        assertEquals("web https://example.com", read("  https://exam\nple.com "))
        assertEquals("app mailto:dev@example.com", read("mailto:dev@example.com"))
        assertEquals("app tel:+123", read("tel:+123"))
        assertEquals("app sms:+123", read("sms:+123"))
        val rest =
            listOf(
                "javascript:alert(1)",
                "java\nscript:alert(1)",
                "data:text/html,x",
                "ssh://host",
                "sftp://host/a",
                "file:///etc/hosts",
                "content://a/b",
                "intent://a#Intent;end",
                "C:/notes.md",
            )
        for (text in rest) assertEquals(text, "other", read(text))
    }

    @Test
    fun aPathIsReadFromTheDocumentsFolderOrTheRoot() {
        assertEquals("remote /home/dev/work/docs/setup.md steps", read("docs/setup.md#steps"))
        assertEquals("remote /home/dev/shared/logo.png null", read("../shared/logo.png"))
        assertEquals("remote /etc/hosts null", read("/etc/hosts"))
        assertEquals("remote /etc null", read("../../../../../etc/"))
        assertEquals("remote / null", read("/"))
        assertEquals("remote /home/dev/work null", read("."))
        assertEquals("remote /home/dev/work/a b.md null", read("a%20b.md"))
        assertEquals("remote /home/dev/work/메모 😀.md null", read("메모 😀.md"))
        assertEquals("remote /home/dev/work/docs/a.md null", read("docs\\a.md"))
        assertEquals("remote /home/dev/work/100%.md null", read("100%.md"))
        // An escaped separator is no separator.
        assertEquals("remote /home/dev/work/a%2Fb.md null", read("a%2Fb.md"))
    }

    @Test
    fun underTheHomeFolderAPathStaysUnderIt() {
        assertEquals("remote docs/b.md null", read("b.md", "docs/a.md"))
        assertEquals("remote b.md null", read("../b.md", "docs/a.md"))
        assertEquals("other", read("../../b.md", "docs/a.md"))
        assertEquals("other", read("..", "docs/a.md"))
        assertEquals("remote /docs/a.md null", read("/docs/a.md", "docs/a.md"))
    }

    @Test
    fun theLinkStaysOutOfItsText() {
        for (text in listOf("#secret", "README.md#secret", "https://secret", "mailto:secret", "secret/a.md")) {
            assertFalse(text, DocLink.of(text, DOCUMENT).toString().contains("secret"))
        }
    }

    @Test
    fun aNameHasTwoDifferentAddressesOfTheSameName() {
        for (name in listOf("far", "123", "제목 1", "-._~")) {
            val whole = DocAddress.encodeWhole(name)
            assertNotEquals(name, DocAddress.encode(name), whole)
            assertEquals(name, DocAddress.decode(whole))
            assertEquals(name, DocAddress.decode(DocAddress.encode(name)))
        }
    }

    private companion object {
        const val DOCUMENT = "/home/dev/work/README.md"
    }
}
