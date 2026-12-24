package dev.tasty.android.settings

import androidx.annotation.StringRes
import io.github.tasty_terminal.tasty.R
import kotlin.math.abs
import kotlin.math.hypot

/**
 * A size the app's window has had, in dp. [split] says that the system showed two apps at once; it
 * is only a part of the size's name.
 */
data class ScreenSize(
    val width: Int,
    val height: Int,
    val split: Boolean = false,
) {
    val landscape: Boolean get() = width > height

    /** The numbers as they are shown, the same in every language and never parted at a line's end. */
    val numbers: String get() = "$width\u00a0×\u00a0$height"

    /** Whether [other] is this size but for a small difference, as a divider that rests a little off makes. */
    fun near(other: ScreenSize): Boolean = abs(width - other.width) <= SLACK && abs(height - other.height) <= SLACK

    fun distance(other: ScreenSize): Float = hypot((width - other.width).toFloat(), (height - other.height).toFloat())

    companion object {
        /** How far each side may be off, in dp, for two sizes to count as one. */
        const val SLACK = 24
    }
}

/** The edges of the window a bay stands on. [side] ones are sidebars, between the other two. */
enum class Edge(
    val id: String,
    @param:StringRes val label: Int,
    val side: Boolean,
) {
    Left("left", R.string.bay_left, true),
    Right("right", R.string.bay_right, true),
    Top("top", R.string.bay_top, false),
    Bottom("bottom", R.string.bay_bottom, false),
    ;

    companion object {
        fun of(id: String): Edge? = entries.firstOrNull { it.id == id }
    }
}

/** The widths of a sidebar, in [dp]. */
enum class BayWidth(
    val id: String,
    @param:StringRes val label: Int,
    val dp: Int,
) {
    Narrow("narrow", R.string.bay_narrow, 48),
    Medium("medium", R.string.bay_medium, 160),
    Wide("wide", R.string.bay_wide, 240),
    ;

    companion object {
        /** A window narrower than this starts a new sidebar [Narrow], a wider one [Medium]. */
        private const val MEDIUM_FROM = 600

        fun of(id: String): BayWidth? = entries.firstOrNull { it.id == id }

        /** The width a new sidebar has in a window [screen] wide. */
        fun firstFor(screen: Int): BayWidth = if (screen < MEDIUM_FROM) Narrow else Medium
    }
}

/** What a bay can hold. */
enum class BayWidget(
    val id: String,
    @param:StringRes val label: Int,
) {
    Logo("logo", R.string.bay_logo),
    Workspaces("workspaces", R.string.bay_workspaces),
    Buttons("buttons", R.string.a11y_easy),
    ;

    /** Whether it can stand on [edge]: the workspaces need a sidebar. */
    fun fits(edge: Edge): Boolean = this != Workspaces || edge.side

    companion object {
        fun of(id: String): BayWidget? = entries.firstOrNull { it.id == id }
    }
}
