package dev.tasty.android.remote.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

class DocPlaceholderTest {
    private fun parse(bytes: ByteArray): Element {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes)).documentElement
    }

    private fun Element.all(name: String): List<Element> {
        val nodes = getElementsByTagNameNS(SVG, name)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    @Test
    fun thePlaceholderHasNoSizeOfItsOwnAndRepeatsItsGlyphFromTheTopLeft() {
        val svg = parse(DocPlaceholder.lostImage)
        assertEquals("svg", svg.localName)
        assertEquals(SVG, svg.namespaceURI)
        // No width, height or view box: the place the page gives sets its size.
        for (attribute in listOf("width", "height", "viewBox", "preserveAspectRatio")) {
            assertEquals(attribute, "", svg.getAttribute(attribute))
        }
        val pattern = svg.all("pattern").single()
        assertEquals("0", pattern.getAttribute("x"))
        assertEquals("0", pattern.getAttribute("y"))
        assertEquals("48", pattern.getAttribute("width"))
        assertEquals("48", pattern.getAttribute("height"))
        assertEquals("userSpaceOnUse", pattern.getAttribute("patternUnits"))
        // The glyph: icon-size-lg (24) in the middle of the cell, in accent-danger-raised.
        val glyph = pattern.all("g").single()
        assertEquals("translate(12 12) scale(1.0)", glyph.getAttribute("transform"))
        assertEquals("#f38ba8", glyph.getAttribute("stroke"))
        val rects = svg.all("rect").filter { it.parentNode == svg }
        assertEquals(3, rects.size)
        // The code ground, the glyphs over it, and the dashed danger edge.
        assertEquals("#313244", rects[0].getAttribute("fill"))
        assertEquals("url(#g)", rects[1].getAttribute("fill"))
        assertEquals("#f38ba8", rects[2].getAttribute("stroke"))
        assertEquals("4", rects[2].getAttribute("rx"))
        assertTrue(rects[2].getAttribute("stroke-dasharray").isNotEmpty())
        // No words, no script, nothing it loads.
        assertEquals(0, svg.all("text").size)
        assertEquals(0, svg.all("script").size)
        assertEquals(0, svg.all("image").size)
        assertEquals("image/svg+xml", DocPlaceholder.MIME)
    }

    @Test
    fun theFailedBoxShowsItsWordsAndTheAddressAsText() {
        val address = "shots/<script>alert(1)</script>&\"x'\u0001.png"
        val svg = parse(DocPlaceholder.failedImage("Failed to load image", address))
        val texts = svg.all("text")
        assertEquals(2, texts.size)
        assertEquals("Failed to load image", texts[0].textContent)
        assertEquals("#f38ba8", texts[0].getAttribute("fill"))
        assertEquals("600", texts[0].getAttribute("font-weight"))
        // The address stays text: nothing of it becomes an element, and what XML cannot hold is replaced.
        assertEquals("shots/<script>alert(1)</script>&\"x'\uFFFD.png", texts[1].textContent)
        assertEquals("monospace", texts[1].getAttribute("font-family"))
        assertEquals("#a6adc8", texts[1].getAttribute("fill"))
        assertEquals(0, svg.all("script").size)
        // A box of one line: as wide as the words and the address, and sized so the page can fit it.
        val width = svg.getAttribute("width").toInt()
        val height = svg.getAttribute("height").toInt()
        assertEquals("0 0 $width $height", svg.getAttribute("viewBox"))
        assertTrue(width > texts[1].getAttribute("x").toInt())
        val box = svg.all("rect").first()
        assertEquals("#313244", box.getAttribute("fill"))
        assertEquals("#f38ba8", box.getAttribute("stroke"))
    }

    @Test
    fun aLongerAddressMakesAWiderBox() {
        fun width(address: String) = parse(DocPlaceholder.failedImage("x", address)).getAttribute("width").toInt()
        assertTrue(width("a.png") < width("shots/a-much-longer-name.png"))
    }

    @Test
    fun wordsInWideCharactersKeepClearOfTheAddress() {
        // An em is 14 pixels; a Korean, Japanese or Chinese character is up to one em wide.
        for (words in listOf("불러오지못함", "読み込み失敗", "图像加载失败")) {
            val texts = parse(DocPlaceholder.failedImage(words, "a.png")).all("text")
            val room = texts[1].getAttribute("x").toInt() - texts[0].getAttribute("x").toInt()
            assertTrue("$words: $room", room >= words.length * 14)
        }
    }

    private companion object {
        const val SVG = "http://www.w3.org/2000/svg"
    }
}
