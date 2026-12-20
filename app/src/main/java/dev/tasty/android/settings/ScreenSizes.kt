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

/**
 * The bay of one edge: whether it is [on], whether it is put away ([collapsed]), a sidebar's
 * [width] (null until it is first set) and its [widgets] in order. Off, it keeps the rest.
 */
data class Bay(
    val on: Boolean = false,
    val collapsed: Boolean = false,
    val width: BayWidth? = null,
    val widgets: List<BayWidget> = emptyList(),
) {
    /** Whether it takes room on screen. */
    val standing: Boolean get() = on && !collapsed
}

/**
 * What the workspace shows at one screen size: the bays, whether the Easy controls buttons
 * ([easy]), the button that lists the workspaces ([list]) and the floating keys ([pad]) show, and
 * the floating keys' [place].
 */
data class SizeSetup(
    val bays: Map<Edge, Bay> = emptyMap(),
    val easy: Boolean = true,
    val pad: Boolean = true,
    val place: PadPlace = PadPlace.FIRST,
    val list: Boolean = false,
) {
    fun bay(edge: Edge): Bay = bays[edge] ?: Bay()

    /** This setup with the bay of [edge] changed by [change]. */
    fun with(
        edge: Edge,
        change: (Bay) -> Bay,
    ): SizeSetup = copy(bays = bays + (edge to change(bay(edge))))

    /** The bay that is on and holds [widget], put away or not; null when it is where it is without bays. */
    fun bayOf(widget: BayWidget): Edge? = Edge.entries.firstOrNull { bay(it).on && widget in bay(it).widgets }

    /** The bays that are on and put away. */
    val collapsed: List<Edge> get() = Edge.entries.filter { bay(it).on && bay(it).collapsed }

    /** The width set for the sidebar of [edge], or the one a new one has in a window [screen] wide. */
    fun width(
        edge: Edge,
        screen: Int,
    ): BayWidth = bay(edge).width ?: BayWidth.firstFor(screen)

    /** This setup with the bay of [edge] turned on or off. One turned on is open, and its width is set. */
    fun turned(
        edge: Edge,
        on: Boolean,
        screen: Int,
    ): SizeSetup = with(edge) { it.copy(on = on, collapsed = false, width = width(edge, screen)) }

    /** This setup with the bay of [edge] put away or opened, when it is on. */
    fun toggled(edge: Edge): SizeSetup = if (bay(edge).on) with(edge) { it.copy(collapsed = !it.collapsed) } else this

    /** This setup with [widget] last on the bay of [edge] and on no other, when it can stand there. */
    fun added(
        edge: Edge,
        widget: BayWidget,
    ): SizeSetup {
        if (!widget.fits(edge) || widget in bay(edge).widgets) return this
        val freed = copy(bays = bays.mapValues { (_, bay) -> bay.copy(widgets = bay.widgets - widget) })
        return freed.with(edge) { it.copy(widgets = it.widgets + widget) }
    }

    /** This setup with [widget] taken off the bay of [edge]. */
    fun removed(
        edge: Edge,
        widget: BayWidget,
    ): SizeSetup = with(edge) { it.copy(widgets = it.widgets - widget) }

    /** This setup with [widget] moved [by] places on the bay of [edge], when it can go there. */
    fun moved(
        edge: Edge,
        widget: BayWidget,
        by: Int,
    ): SizeSetup =
        with(edge) { bay ->
            val from = bay.widgets.indexOf(widget)
            val to = from + by
            if (from < 0 || to !in bay.widgets.indices) {
                bay
            } else {
                bay.copy(widgets = bay.widgets.toMutableList().apply { add(to, removeAt(from)) })
            }
        }

    /**
     * The width each standing sidebar is drawn at in a window [screen] dp wide. While the two
     * leave the workspace less than [WORKSPACE_MIN], the wider one is drawn narrow, the right one
     * first when they are equal.
     */
    fun drawnWidths(screen: Float): Map<Edge, BayWidth> {
        val widths =
            listOf(Edge.Left, Edge.Right)
                .filter { bay(it).standing }
                .associateWith { width(it, screen.toInt()) }
                .toMutableMap()
        while (screen - widths.values.sumOf { it.dp + LINE } < WORKSPACE_MIN) {
            val wider = widths.filterValues { it != BayWidth.Narrow }.maxWithOrNull(WIDER) ?: break
            widths[wider.key] = BayWidth.Narrow
        }
        return widths
    }

    /** Whether a sidebar on [edge] could have [step] in a window [screen] dp wide, beside the other as it is set. */
    fun leavesRoom(
        edge: Edge,
        step: BayWidth,
        screen: Int,
    ): Boolean {
        val other = if (edge == Edge.Left) Edge.Right else Edge.Left
        val taken = if (bay(other).on) width(other, screen).dp + LINE else 0
        return screen - taken - step.dp - LINE >= WORKSPACE_MIN
    }

    companion object {
        /** The line between a bay and the workspace, outside the bay's size, in dp. */
        const val LINE = 1

        /** The least width the sidebars leave the workspace, in dp. */
        const val WORKSPACE_MIN = 160

        /**
         * The default layout of [size]: in landscape a left sidebar with the logo and the
         * workspaces, in portrait no bay and the button that lists the workspaces.
         */
        fun defaultFor(size: ScreenSize): SizeSetup =
            if (size.landscape) {
                SizeSetup()
                    .turned(Edge.Left, on = true, screen = size.width)
                    .added(Edge.Left, BayWidget.Logo)
                    .added(Edge.Left, BayWidget.Workspaces)
            } else {
                SizeSetup(list = true)
            }

        /** Orders sidebars by width, and the right one after the left one of the same width. */
        private val WIDER = compareBy<Map.Entry<Edge, BayWidth>>({ it.value.dp }, { it.key })
    }
}

/** A size with a [setup] of its own, and the other sizes that use it ([uses]). */
data class SizeEntry(
    val size: ScreenSize,
    val setup: SizeSetup,
    val uses: List<ScreenSize> = emptyList(),
)

/**
 * The screen sizes the app knows, in the order they were set up. Before there is one, the window
 * has the setup [first], or the default layout when that is null. [last] is the known size the window had last: a new size can take its
 * settings.
 */
data class ScreenSizes(
    val entries: List<SizeEntry> = emptyList(),
    val first: SizeSetup? = null,
    val last: ScreenSize? = null,
) {
    /** The size [size] counts as, the nearest within the slack, or null for a size that is new. */
    fun match(size: ScreenSize): ScreenSize? =
        entries
            .flatMap { listOf(it.size) + it.uses }
            .filter { it.near(size) }
            .minByOrNull { it.distance(size) }

    /** Whether [size] has settings, its own or another size's. */
    fun known(size: ScreenSize): Boolean = match(size) != null

    /** The entry whose settings [size] uses; null for a size that is new. */
    fun entryOf(size: ScreenSize): SizeEntry? =
        match(size)?.let { known -> entries.first { it.size == known || known in it.uses } }

    /** Whether [size] has settings of its own. */
    fun own(size: ScreenSize): Boolean = match(size).let { known -> entries.any { it.size == known } }

    /** The entry whose settings a window of [size] shows: for a new size, the nearest one's. */
    fun inUse(size: ScreenSize): SizeEntry? = entryOf(size) ?: entries.minByOrNull { it.size.distance(size) }

    /** What a window of [size] shows. */
    fun setup(size: ScreenSize): SizeSetup = inUse(size)?.setup ?: first ?: SizeSetup.defaultFor(size)

    /** The size a new one can share the settings of: the one used before, or else the one on screen. */
    fun before(size: ScreenSize): ScreenSize? = last?.takeIf(::known) ?: inUse(size)?.size

    /** These sizes with the settings a window of [size] shows changed by [change]. */
    fun changed(
        size: ScreenSize,
        change: (SizeSetup) -> SizeSetup,
    ): ScreenSizes {
        val target = inUse(size) ?: return copy(first = change(setup(size)))
        return copy(entries = entries.map { if (it.size == target.size) it.copy(setup = change(it.setup)) else it })
    }

    /** These sizes once the window has come to rest at [size]: the first one is set up, a known one is the last. */
    fun rested(size: ScreenSize): ScreenSizes =
        when {
            entries.isEmpty() -> copy(entries = listOf(SizeEntry(size, setup(size))), last = size)
            else -> match(size)?.let { copy(last = it) } ?: this
        }

    /** These sizes with settings of its own for [size], a copy of what it shows. */
    fun setUp(size: ScreenSize): ScreenSizes {
        if (own(size)) return this
        val known = match(size) ?: size
        val entry = SizeEntry(known, setup(size))
        val kept = entries.map { it.copy(uses = it.uses - known) }
        return copy(entries = kept + entry, last = if (last == null) known else last)
    }

    /** These sizes with settings of its own for [size], the default layout. */
    fun defaulted(size: ScreenSize): ScreenSizes = setUp(size).changed(size) { SizeSetup.defaultFor(size) }

    /** These sizes with the new [size] on the settings of [with]. */
    fun shared(
        size: ScreenSize,
        with: ScreenSize,
    ): ScreenSizes {
        if (known(size)) return this
        val target = entryOf(with) ?: return this
        return copy(entries = entries.map { if (it.size == target.size) it.copy(uses = it.uses + size) else it })
    }

    /** These sizes without [size], which shared another's settings. */
    fun forgotten(size: ScreenSize): ScreenSizes =
        copy(entries = entries.map { it.copy(uses = it.uses - size) }, last = last.takeIf { it != size })

    /** These sizes without the settings of [size] and the sizes that used them. One always stays. */
    fun removed(size: ScreenSize): ScreenSizes {
        val entry = entries.firstOrNull { it.size == size } ?: return this
        if (entries.size == 1) return this
        return copy(entries = entries - entry, last = last.takeIf { it != size && it !in entry.uses })
    }
}
