package dev.tasty.android.ui.parts

import org.junit.Assert.assertEquals
import org.junit.Test

class EditorLinesTest {
    @Test
    fun anEmptyTextHasOneLine() {
        assertEquals(listOf(0), EditorLines.starts(""))
    }

    @Test
    fun everyLineFeedStartsALine() {
        assertEquals(listOf(0, 5, 6, 10), EditorLines.starts("Host\n\nabc\n"))
    }

    @Test
    fun aLongLineIsStillOneLine() {
        assertEquals(listOf(0), EditorLines.starts("x".repeat(500)))
    }

    @Test
    fun aCarriageReturnDoesNotStartALine() {
        assertEquals(listOf(0, 3), EditorLines.starts("a\r\nb"))
    }

    @Test
    fun theGutterHasRoomForThreeDigitsAtLeast() {
        assertEquals(3, EditorLines.gutterDigits(0))
        assertEquals(3, EditorLines.gutterDigits(1))
        assertEquals(3, EditorLines.gutterDigits(999))
    }

    @Test
    fun theGutterGrowsWithTheLargestLineNumber() {
        assertEquals(4, EditorLines.gutterDigits(1000))
        assertEquals(4, EditorLines.gutterDigits(9999))
        assertEquals(5, EditorLines.gutterDigits(10000))
    }
}
