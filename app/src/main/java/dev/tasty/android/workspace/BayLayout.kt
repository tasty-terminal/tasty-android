package dev.tasty.android.workspace

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.BayWidth
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.ShownLayout
import kotlin.math.floor
import dev.tasty.android.ui.TastyTokens as T

/**
 * The letters of the workspace [name] in a narrow sidebar: the first two of it, or the first and its number when the
 * name ends in one of one or two digits, so Workspace 1 and Workspace 2 differ.
 */
internal fun initials(name: String): String {
    val points = name.codePoints().toArray()
    val number = ENDING_NUMBER.find(name)?.value
    return if (number != null) {
        String(points, 0, 1) + number
    } else {
        String(points, 0, minOf(2, points.size))
    }
}

private val ENDING_NUMBER = Regex("[0-9]{1,2}$")

/**
 * How a sidebar's widgets share its height, in whole rows: [slots] for the Easy controls buttons and
 * [rows] for the workspaces, which scroll when there are more ([scrolls]). [whole] says there is no
 * room for one row of the list: then everything over Collapse scrolls as one.
 */
internal data class BayShare(
    val slots: Int,
    val rows: Int,
    val scrolls: Boolean,
    val whole: Boolean,
) {
    companion object {
        /**
         * The share in a sidebar [height] tall. With both, the buttons take up to half of what the
         * logo and Collapse leave, and the list the rest. In a [narrow] one the two ends of the
         * scroll lane take one row of the list.
         */
        fun of(
            height: Dp,
            widgets: List<BayWidget>,
            workspaces: Int,
            buttons: Int,
            narrow: Boolean,
        ): BayShare {
            val row = T.androidPopupRowHeight
            val hasList = BayWidget.Workspaces in widgets
            val hasButtons = BayWidget.Buttons in widgets && buttons > 0
            val fixed = if (BayWidget.Logo in widgets) row * 2 else row
            val free = height - fixed - T.borderWidth * widgets.size
            val slots =
                if (hasButtons) {
                    minOf(buttons, maxOf(1, wholeIn(if (hasList) free / 2 else free, row)))
                } else {
                    0
                }
            // New workspace takes a row after the list.
            val room = wholeIn(free - row * slots, row) - 1
            val scrolls = hasList && workspaces > room
            val rows = if (scrolls && narrow) room - 1 else minOf(room, workspaces)
            return BayShare(slots, rows, scrolls, hasList && rows < 1)
        }
    }
}

/** How many cells the buttons have in a top or bottom bar [length] wide. */
internal fun acrossSlots(
    length: Dp,
    widgets: List<BayWidget>,
): Int {
    val others = if (BayWidget.Logo in widgets) 2 else 1
    return maxOf(1, wholeIn(length - T.androidBayHeight * others - T.borderWidth * widgets.size, T.androidBayHeight))
}

/**
 * How many slots the Easy controls buttons have in a window whose area inside the system bars is
 * [width] by [height]: in the bay that holds them, or in the tab bar of a single pane.
 */
internal fun ShownLayout.buttonSlots(
    width: Dp,
    height: Dp,
    buttons: Int,
): Int {
    val widths = drawnWidths(width.value)
    val edge = setup.bayOf(BayWidget.Buttons)
    if (edge == null) {
        return quickSlots(width - widths.values.sumOf { it.dp + ShownLayout.LINE }.dp)
    }
    val widgets = setup.bay(edge).widgets
    if (!edge.side) return acrossSlots(width, widgets)
    val bars = listOf(Edge.Top, Edge.Bottom).count(::standing)
    val tall = height - (T.androidBayHeight + T.borderWidth) * bars
    return BayShare.of(tall, widgets, 1, buttons, widths[edge] == BayWidth.Narrow).slots
}

/** How many whole [cell]s there are in [room]. Half a thousandth of rounding does not lose one. */
internal fun wholeIn(
    room: Dp,
    cell: Dp,
): Int = floor(room / cell + ROUNDING).toInt()

private const val ROUNDING = 0.0005f
