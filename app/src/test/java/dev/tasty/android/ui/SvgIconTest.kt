package dev.tasty.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** What the app reads from an SVG file the user adds as an icon. */
class SvgIconTest {
    private fun read(text: String) = SvgIcon.read(text.toByteArray())

    @Test
    fun shapesAreReadWithTheirPaint() {
        val read =
            read(
                """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24">
                  <path d="M0 0h24v24z" fill="#ff0000"/>
                  <circle cx="12" cy="12" r="4" style="fill:none;stroke:rgb(0,0,255);stroke-width:2"/>
                </svg>""",
            )
        val drawing = (read as SvgRead.Drawn).drawing
        assertEquals(24f, drawing.width)
        assertEquals(2, drawing.shapes.size)
        assertEquals(0xFFFF0000, drawing.shapes[0].fill)
        assertEquals(null, drawing.shapes[1].fill)
        assertEquals(0xFF0000FF, drawing.shapes[1].stroke)
        assertEquals(2f, drawing.shapes[1].strokeWidth)
    }

    @Test
    fun aFileThatIsNotAnSvgIsSaidToBeOne() {
        assertEquals(SvgRead.NotSvg, read("not an image"))
        assertEquals(SvgRead.NotSvg, read("<html><body/></html>"))
    }

    @Test
    fun whatTheAppCannotDrawIsRefused() {
        val text = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><text x="0" y="12">A</text></svg>"""
        assertEquals(SvgRead.CantDraw, read(text))
        assertEquals(SvgRead.CantDraw, read("""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"/>"""))
        val gradient =
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24">""" +
                """<rect width="4" height="4" fill="url(#g)"/></svg>"""
        assertEquals(SvgRead.CantDraw, read(gradient))
    }

    @Test
    fun aLargeFileIsRefused() {
        val big = "<svg xmlns=\"http://www.w3.org/2000/svg\">" + " ".repeat(SvgIcon.MAX_BYTES) + "</svg>"
        assertEquals(SvgRead.CantDraw, read(big))
    }

    @Test
    fun aDocumentTypeIsRefused() {
        val text =
            """<?xml version="1.0"?><!DOCTYPE svg [<!ENTITY x SYSTEM "file:///etc/passwd">]>
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path d="M0 0h1v1z"/></svg>"""
        assertEquals(SvgRead.NotSvg, read(text))
    }
}
