package dev.tasty.android.settings

import kotlin.math.abs

/**
 * One key of the floating keys: the combination it types, and the [icon] the user picked in place of the
 * key's own picture.
 */
data class PadKey(
    val chord: KeyChord,
    val icon: IconRef? = null,
)

/**
 * The floating keys: whether the pad is [on], and its grid of [rows] by [cols] cells. [keys] has
 * one entry per cell in reading order, null for an empty cell.
 */
data class FloatingKeys(
    val on: Boolean,
    val rows: Int,
    val cols: Int,
    val keys: List<PadKey?>,
) {
    init {
        require(rows in 1..MAX_ROWS && cols in 1..MAX_COLS && keys.size == rows * cols) {
            "$rows by $cols with ${keys.size} cells"
        }
    }

    /** How many cells hold a key. */
    val count: Int get() = keys.count { it != null }

    /** Whether the size, the keys and their pictures are the first setup's. */
    val isFirst: Boolean get() = copy(on = FIRST.on) == FIRST

    /** Whether there is a cell at [row] and [col], from 0. */
    fun has(
        row: Int,
        col: Int,
    ): Boolean = row in 0 until rows && col in 0 until cols

    /** The key at [row] and [col], or null when the cell is empty or not there. */
    fun at(
        row: Int,
        col: Int,
    ): PadKey? = if (has(row, col)) keys[row * cols + col] else null

    /** This pad with [key] in the cell at [row] and [col], when there is one. */
    fun with(
        row: Int,
        col: Int,
        key: PadKey?,
    ): FloatingKeys =
        if (has(row, col)) copy(keys = keys.toMutableList().apply { set(row * cols + col, key) }) else this

    /** This pad with two cells' keys changed places. */
    fun swapped(
        row: Int,
        col: Int,
        toRow: Int,
        toCol: Int,
    ): FloatingKeys {
        if (!has(row, col) || !has(toRow, toCol)) return this
        val key = at(row, col)
        return with(row, col, at(toRow, toCol)).with(toRow, toCol, key)
    }

    /** This pad at another size: each key keeps its row and column, and the ones outside are gone. */
    fun resized(
        rows: Int,
        cols: Int,
    ): FloatingKeys = copy(rows = rows, cols = cols, keys = List(rows * cols) { at(it / cols, it % cols) })

    /** How many keys another size would remove. */
    fun lostAt(
        rows: Int,
        cols: Int,
    ): Int = count - resized(rows, cols).count

    /** The user's SVGs some key uses. */
    fun usedIcons(): Set<String> = keys.mapNotNull { (it?.icon as? IconRef.User)?.file }.toSet()

    companion object {
        const val MAX_ROWS = 5
        const val MAX_COLS = 6

        /** The first setup: on, with PageDown, Up and PageUp over Left, Down and Right. */
        val FIRST =
            FloatingKeys(
                on = true,
                rows = 2,
                cols = 3,
                keys = listOf("pagedown", "up", "pageup", "left", "down", "right").map { PadKey(KeyChord(key = it)) },
            )
    }
}

/**
 * Where the pad is on one axis: attached to the [Start] (left or top) or the [End] of its area, or
 * [Free], at a share of the length it can move over.
 */
sealed interface PadAxis {
    data object Start : PadAxis

    data object End : PadAxis

    data class Free(
        val share: Float,
    ) : PadAxis

    /**
     * The pad's offset, for a pad of [size] in an area of [area]. [whole] is the area's length
     * without an open on-screen keyboard: a free pad keeps its place in that, and moves only as
     * far as it must to be in [area]. A pad longer than the area covers it.
     */
    fun offset(
        size: Float,
        area: Float,
        whole: Float = area,
    ): Float {
        val room = area - size
        return when (this) {
            Start -> 0f
            End -> room
            is Free -> (share * (whole - size)).coerceIn(minOf(0f, room), maxOf(0f, room))
        }
    }

    companion object {
        /**
         * Where a pad moved to [at] goes: flush to an edge of the area within [snap] of it, else
         * free. It never leaves the area, and a pad longer than the area always covers it.
         */
        fun moved(
            at: Float,
            size: Float,
            area: Float,
            snap: Float,
            whole: Float = area,
        ): PadAxis {
            val room = area - size
            val inside = at.coerceIn(minOf(0f, room), maxOf(0f, room))
            val toStart = abs(inside)
            val toEnd = abs(inside - room)
            return when {
                toStart <= snap && toStart <= toEnd -> Start
                toEnd <= snap -> End
                whole == size -> Free(0f)
                else -> Free(inside / (whole - size))
            }
        }
    }
}

/** Where the pad is. It belongs to this device's screen, so a settings file does not hold it. */
data class PadPlace(
    val x: PadAxis,
    val y: PadAxis,
) {
    companion object {
        /** Where the pad first shows: the right edge, halfway down. */
        val FIRST = PadPlace(PadAxis.End, PadAxis.Free(0.5f))
    }
}
