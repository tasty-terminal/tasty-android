package dev.tasty.android.ui

/** The lengths of a popup with a field, in pixels. */
internal class FieldLengths(
    val border: Int,
    val title: Int,
    /** The room over the words, between the words and the buttons, and under the buttons. */
    val inset: Int,
    /** The least each of these three shrinks to. */
    val tight: Int,
)

/** How a popup with a field stands: with its [title] row or without, with its three [inset]s, and whether it [scrolls]. */
internal data class FieldFit(
    val title: Boolean,
    val inset: Int,
    val scrolls: Boolean,
)

/**
 * How a popup whose words, field and buttons are [content] high stands in an area [free] high. The
 * margin over and under it is what is left, so it gives way first. Then the insets do, and then the
 * title row, after which the margin and the insets have its room. When that is not enough either,
 * all of it scrolls as one.
 */
internal fun fitField(
    free: Int,
    content: Int,
    lengths: FieldLengths,
): FieldFit {
    val room = free - lengths.border * 2 - content
    for (title in listOf(true, false)) {
        val inset = Math.floorDiv(room - (if (title) lengths.title else 0), INSETS)
        if (inset >= lengths.tight) return FieldFit(title, minOf(inset, lengths.inset), scrolls = false)
    }
    return FieldFit(title = false, lengths.tight, scrolls = true)
}

/** Over the words, over the buttons and under them. */
internal const val INSETS = 3

/**
 * What is in view of a run with a field that scrolls, [length] long: it opens [from] there, shows
 * [height] of it, and has [tail] of empty room after its end.
 */
internal data class FieldView(
    val from: Int,
    val height: Int,
    val tail: Int,
    val length: Int,
) {
    /** The furthest it scrolls. */
    val most: Int get() = length + tail - height

    /** Whether all of [part] is in view while the scroll stands [at]. */
    fun shows(
        part: Part,
        at: Int,
    ): Boolean = part.top >= at && part.bottom <= at + height

    /** Where the scroll may rest: no part is cut at either edge, unless there is no other way to see all of one. */
    fun rests(parts: Collection<Part>): List<Int> {
        // An edge of the view at an edge of a part, on either side of it.
        val edges = parts.flatMap { listOf(it.top, it.bottom) }
        val clean =
            (edges + edges.map { it - height } + listOf(0, from, most))
                .filter { at -> at in 0..most && parts.none { it.isCutAt(at) || it.isCutAt(at + height) } }
        val hidden = parts.filter { part -> clean.none { shows(part, it) } }.map { it.top }.filter { it in 0..most }
        return (clean + hidden).distinct().sorted()
    }

    companion object {
        /**
         * The view of a run [length] long in [room]. It opens at the top, or as far down as it takes
         * to have the [field] in use whole in view with the words under it, which end at [foot]. When
         * both do not fit, the field is at the top. Under the last whole part [pad] is kept as far as
         * the next part leaves it.
         */
        fun of(
            parts: Collection<Part>,
            length: Int,
            room: Int,
            field: Part?,
            foot: Int,
            pad: Int,
        ): FieldView {
            val down = if (field == null) 0 else minOf(field.top, foot - room).coerceAtLeast(0)
            val from = if (parts.any { it.isCutAt(down) }) parts.map { it.top }.filter { it >= down }.min() else down
            val last = parts.map { it.bottom - from }.filter { it in 1..room }.maxOrNull()
            val height =
                if (last == null) {
                    room
                } else {
                    val next = parts.map { it.top - from }.filter { it >= last }.minOrNull() ?: Int.MAX_VALUE
                    minOf(room, last + minOf(pad, next - last))
                }
            val end = length - height
            val tail =
                if (parts.none { it.isCutAt(end) }) {
                    0
                } else {
                    parts.map { it.top - end }.filter { it >= 0 }.minOrNull() ?: 0
                }
            return FieldView(from, height, tail, length)
        }
    }
}

private fun Part.isCutAt(y: Int): Boolean = y in top + 1..<bottom
