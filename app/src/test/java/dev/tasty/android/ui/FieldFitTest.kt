package dev.tasty.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How a popup with a field stands in an area of any height, and what of it is in view when it scrolls. */
class FieldFitTest {
    /** One pixel is one dp. */
    private val plain = FieldLengths(border = 1, title = 48, inset = 16, tight = 4)

    /** The pixels of a screen with 2.625 of them in a dp, each length rounded by itself. */
    private val dense = FieldLengths(border = 3, title = 126, inset = 42, tight = 11)

    /** A field and a row of buttons. */
    private val content = 48 + 48
    private val denseContent = 126 + 126

    @Test
    fun theMarginTheInsetsAndTheTitleGiveWayInTurn() {
        assertEquals(FieldFit(title = true, 16, scrolls = false), fitField(600, content, plain))
        assertEquals(FieldFit(title = true, 16, scrolls = false), fitField(194, content, plain))
        assertEquals(FieldFit(title = true, 15, scrolls = false), fitField(193, content, plain))
        assertEquals(FieldFit(title = true, 4, scrolls = false), fitField(158, content, plain))
        // The room of the title goes to the insets.
        assertEquals(FieldFit(title = false, 16, scrolls = false), fitField(157, content, plain))
        assertEquals(FieldFit(title = false, 15, scrolls = false), fitField(145, content, plain))
        assertEquals(FieldFit(title = false, 4, scrolls = false), fitField(110, content, plain))
        assertEquals(FieldFit(title = false, 4, scrolls = true), fitField(109, content, plain))
        assertEquals(FieldFit(title = false, 4, scrolls = true), fitField(0, content, plain))
    }

    @Test
    fun theLeastIsReckonedInWholePixels() {
        assertEquals(FieldFit(title = false, 11, scrolls = false), fitField(291, denseContent, dense))
        assertTrue(fitField(290, denseContent, dense).scrolls)
        // What phones on their side leave over the keyboard.
        assertEquals(FieldFit(title = false, 20, scrolls = false), fitField(320, denseContent, dense))
        assertEquals(FieldFit(title = false, 24, scrolls = false), fitField(330, denseContent, dense))
        // A reason of one line.
        assertTrue(fitField(330, denseContent + 51, dense).scrolls)
        assertEquals(FieldFit(title = true, 11, scrolls = false), fitField(417, denseContent, dense))
        assertEquals(FieldFit(title = false, 42, scrolls = false), fitField(416, denseContent, dense))
    }

    private fun Part.isCutAt(y: Int) = y in top + 1..<bottom

    /** A field at the top, [lines] of 15 under it, and a button. */
    private fun run(lines: Int): List<Part> {
        val reason = List(lines) { Part(56 + it * 15, 71 + it * 15) }
        val foot = reason.lastOrNull()?.bottom ?: 52
        return listOf(Part(4, 52)) + reason + Part(foot + 4, foot + 52)
    }

    private fun view(
        parts: List<Part>,
        room: Int,
        field: Part = parts.first(),
        foot: Int = parts[parts.size - 2].bottom,
    ) = FieldView.of(parts, parts.last().bottom + 4, room, field, foot, pad = 4)

    @Test
    fun buttonsThatDoNotFitWholeAreOutOfView() {
        // The field and the inset over the buttons.
        assertEquals(FieldView(from = 0, height = 56, tail = 0, length = 108), view(run(0), 98))
        // The inset over the field goes when only the field fits.
        val least = view(run(0), 48)
        assertEquals(FieldView(from = 4, height = 48, tail = 0, length = 108), least)
        assertEquals(listOf(4, 56), least.rests(run(0)))
    }

    @Test
    fun theReasonIsInViewWithItsField() {
        val one = run(1)
        assertEquals(FieldView(from = 0, height = 75, tail = 0, length = 127), view(one, 120))
        // It goes down only as far as the reason takes.
        assertEquals(1, view(one, 70).from)
        // A reason too long for the room: the field at the top, then as many whole lines as fit.
        val long = view(run(6), 90)
        assertEquals(4, long.from)
        assertEquals(82, long.height)
    }

    @Test
    fun noLineOverTheFieldIsCutWhereItOpens() {
        // Two lines, the field and a button.
        val parts = listOf(Part(4, 23), Part(23, 42), Part(50, 98), Part(102, 150))

        fun from(room: Int) = view(parts, room, field = parts[2], foot = 98).from
        assertEquals(0, from(98))
        assertEquals(3, from(95))
        // The top of the first line, then the middle of it, and the middle of the second.
        assertEquals(4, from(94))
        assertEquals(23, from(93))
        assertEquals(23, from(75))
        assertEquals(50, from(74))
        assertEquals(50, from(48))
    }

    private fun cutAt(
        parts: List<Part>,
        view: FieldView,
        at: Int,
    ) = parts.filter { part -> listOf(at, at + view.height).any { part.isCutAt(it) } }

    @Test
    fun allCanBeSeenAndNothingIsCutWhereItOpens() {
        for (lines in 0..8) {
            val parts = run(lines)
            for (room in 48..parts.last().bottom + 3) {
                val view = view(parts, room)
                val rests = view.rests(parts)
                val what = "$lines lines in $room"
                assertTrue(what, view.from in rests)
                assertTrue(what, view.height <= room && rests.all { it in 0..view.most })
                for (part in parts) assertTrue("$what: $part", rests.any { view.shows(part, it) })
                assertEquals(what, emptyList<Part>(), cutAt(parts, view, view.from))
            }
        }
    }

    @Test
    fun nothingIsCutAnywhereItRestsWithTheFieldAndAShortReason() {
        for (lines in 0..2) {
            val parts = run(lines)
            // A line that fits beside neither the field nor the button cannot be seen without a cut.
            for (room in (if (lines == 0) 48 else 67)..parts.last().bottom + 3) {
                val view = view(parts, room)
                for (at in view.rests(parts)) {
                    assertEquals("$lines lines in $room at $at", emptyList<Part>(), cutAt(parts, view, at))
                }
            }
        }
    }

    /** Two questions of a sign-in: a line and the field under it, twice, and a button. */
    private val questions =
        listOf(Part(4, 23), Part(31, 79), Part(87, 106), Part(114, 162), Part(166, 214))

    @Test
    fun itRestsOnACutOnlyWhereAPartCannotBeSeenWithoutOne() {
        val runs = (0..8).map { run(it) to 0 } + listOf(1, 3).map { questions to it }
        for ((parts, field) in runs) {
            for (room in 48..parts.last().bottom + 3) {
                val foot = if (parts === questions) parts[field].bottom else parts[parts.size - 2].bottom
                val view = view(parts, room, parts[field], foot)
                val clean = (0..view.most).filter { cutAt(parts, view, it).isEmpty() }
                for (at in view.rests(parts).filter { it !in clean }) {
                    val what = "${parts.size} parts in $room, field $field, at $at"
                    assertTrue(what, parts.any { part -> part.top == at && clean.none { view.shows(part, it) } })
                }
            }
        }
    }

    @Test
    fun scrolledBackToTheWordsOverAFieldNothingIsCut() {
        // At the second question; back at the first line, the first field is whole under it.
        val view = view(questions, 80, questions[3], questions[3].bottom)
        val back = view.rests(questions).filter { view.shows(questions[0], it) }
        assertTrue(back.isNotEmpty())
        for (at in back) assertEquals("at $at", emptyList<Part>(), cutAt(questions, view, at))
        // Three lines under a field: between the field and the button they stand whole.
        val three = run(3)
        val under = view(three, 66)
        for (at in under.rests(three)) assertEquals("at $at", emptyList<Part>(), cutAt(three, under, at))
    }
}
