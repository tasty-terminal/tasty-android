package dev.tasty.android.ui

/** The lengths of a list popup in pixels: of what may stand in it, and of the [margin] over and under it. */
internal class PopupLengths(
    val row: Int,
    val border: Int,
    val margin: Int,
    /** The title row or the back row; 0 without one. */
    val title: Int,
    /** The description; 0 without one. */
    val note: Int,
    /** The row that stays under the list; 0 without one. */
    val foot: Int,
) {
    /** The least height the popup needs: its border, one row of the list and the row under it. */
    val least: Int get() = border * 2 + row + foot
}

/** What a list popup shows in its area: whole [rows], with the [margin] over and under it. */
internal data class PopupFit(
    val margin: Int,
    val rows: Int,
    val title: Boolean = true,
    val note: Boolean = true,
)

/**
 * How a popup with [count] rows stands in an area [free] high: as many whole rows as fit, at least
 * one. When the title, the description and one row do not fit together, these give way in turn and
 * only as far as that row needs: the description, the margin over and under the popup, the title.
 */
internal fun fitRows(
    free: Int,
    count: Int,
    lengths: PopupLengths,
): PopupFit {
    val room = free - lengths.border * 2 - lengths.foot
    val most = count.coerceAtLeast(1)

    fun rows(above: Int) = Math.floorDiv(room - lengths.margin * 2 - above, lengths.row)
    val withNote = rows(lengths.title + lengths.note)
    if (withNote >= 1) return PopupFit(lengths.margin, minOf(withNote, most))
    val withTitle = rows(lengths.title)
    if (withTitle >= 1) return PopupFit(lengths.margin, minOf(withTitle, most), note = false)
    val title = room - lengths.title >= lengths.row
    val left = room - (if (title) lengths.title else 0) - lengths.row
    return PopupFit(Math.floorDiv(left, 2).coerceIn(0, lengths.margin), 1, title, note = false)
}

/** Whether the user can pick this item. */
private val PopupItem.picks: Boolean get() = this is PopupItem.Action && enabled

/** The item a list opens with in view: the first that can be picked, or the first of all when none can. */
internal fun firstPick(items: List<PopupItem>): Int = items.indexOfFirst { it.picks }.coerceAtLeast(0)

/** The row at the top of a list of [rows] rows that opens with the item [shown] in view, no further down than that takes. */
internal fun openAt(
    shown: Int,
    rows: Int,
): Int = maxOf(0, shown - rows + 1)

/** Whether an item that can be picked is in view while [first] is the row at the top of [rows]. */
internal fun picksInView(
    items: List<PopupItem>,
    first: Int,
    rows: Int,
): Boolean {
    val top = first.coerceIn(0, maxOf(0, items.size - rows))
    return items.subList(top, minOf(items.size, top + rows)).any { it.picks }
}
