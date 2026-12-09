package dev.tasty.android.terminal

/**
 * The rows of the notice a terminal view draws over its last rows when the shell exited or could
 * not start. [wrap] breaks a text into the lines of the view's width.
 *
 * Tasty's own words are never cut: the exited notice, the words before the reason and the action
 * line. Only the reason, the system's text, is cut at its end with an ellipsis, so the notice of a
 * start failure takes at most [MAX_ROWS] rows unless Tasty's words alone need more.
 */
internal object TerminalNotice {
    const val MAX_ROWS = 3
    const val ELLIPSIS = "…"

    /** The rows of the exited notice: [words] whole. */
    fun exited(
        words: String,
        wrap: (String) -> List<String>,
    ): List<String> = wrap(words)

    /**
     * The rows of a start failure: [lead] (the words before the reason) and [reason] share the rows
     * the [action] line leaves, and the action line starts a row of its own under them. An empty
     * reason draws nothing in its place, with no ellipsis.
     */
    fun startFailed(
        lead: String,
        reason: String,
        action: String,
        wrap: (String) -> List<String>,
    ): List<String> {
        val actionRows = wrap(action)
        if (reason.isEmpty()) return wrap(lead.trimEnd()) + actionRows
        val left = MAX_ROWS - actionRows.size
        val shortest = wrap(lead + ELLIPSIS)
        if (shortest.size > left) return shortest + actionRows
        val whole = wrap(lead + reason)
        if (whole.size <= left) return whole + actionRows
        // The longest start of the reason that, with the ellipsis, still fits the rows left. Zero
        // characters fit, as checked above.
        val ends = codePointEnds(reason)
        var low = 0
        var high = ends.size - 1
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (wrap(cut(lead, reason, ends[mid])).size <= left) low = mid else high = mid - 1
        }
        return wrap(cut(lead, reason, ends[low])) + actionRows
    }

    /**
     * The words before the reason in [template], the start failure text whose reason mark `%1$s`
     * comes last, or null when the mark is not last.
     */
    fun lead(template: String): String? =
        if (template.endsWith(REASON_MARK)) template.dropLast(REASON_MARK.length) else null

    private fun cut(
        lead: String,
        reason: String,
        end: Int,
    ): String = lead + reason.substring(0, end).trimEnd() + ELLIPSIS

    /** The string index after each count of leading code points, from 0 to all of them. */
    private fun codePointEnds(text: String): IntArray {
        val ends = IntArray(text.codePointCount(0, text.length) + 1)
        var index = 0
        for (i in 1 until ends.size) {
            index = text.offsetByCodePoints(index, 1)
            ends[i] = index
        }
        return ends
    }

    private const val REASON_MARK = "%1\$s"
}
