package dev.tasty.android.settings

import java.util.UUID
import kotlin.math.roundToLong

/**
 * The bar of one edge in a layout: whether it is [on], a sidebar's [width] (null fits it to the
 * window) and its [widgets] in order. Off, it keeps the rest. Whether it is put away belongs to a
 * screen size ([SizeChoice]).
 */
data class LayoutBay(
    val on: Boolean = false,
    val width: BayWidth? = null,
    val widgets: List<BayWidget> = emptyList(),
)

/**
 * What a layout holds: the bars, whether the Easy controls buttons ([easy]), the button that lists
 * the workspaces ([list]) and the floating keys ([pad]) show, and the floating keys' [place].
 *
 * Two setups that show the same are equal, because [of] makes them all in one form: [bays] has
 * every edge, only a sidebar has a width, a widget stands once and where it fits, and the place has
 * four decimals.
 */
@ConsistentCopyVisibility
data class LayoutSetup private constructor(
    val bays: Map<Edge, LayoutBay>,
    val easy: Boolean,
    val list: Boolean,
    val pad: Boolean,
    val place: PadPlace,
) {
    fun bay(edge: Edge): LayoutBay = bays.getValue(edge)

    /** The bar that is on and holds [widget], or null when the widget stands where it does without bars. */
    fun bayOf(widget: BayWidget): Edge? = Edge.entries.firstOrNull { bay(it).on && widget in bay(it).widgets }

    /** The width set for the sidebar of [edge], or the one a new one has in a window [screen] wide. */
    fun width(
        edge: Edge,
        screen: Int,
    ): BayWidth = bay(edge).width ?: BayWidth.firstFor(screen)

    /** This setup with the bar of [edge] turned on or off. The first time a sidebar is on, its width is set. */
    fun turned(
        edge: Edge,
        on: Boolean,
        screen: Int,
    ): LayoutSetup = at(edge) { it.copy(on = on, width = if (on) width(edge, screen) else it.width) }

    /** This setup with the sidebar of [edge] set to [width]. */
    fun widened(
        edge: Edge,
        width: BayWidth,
    ): LayoutSetup = at(edge) { it.copy(width = width) }

    /** This setup with [widget] last on the bar of [edge] and on no other, when it can stand there. */
    fun added(
        edge: Edge,
        widget: BayWidget,
    ): LayoutSetup {
        if (!widget.fits(edge) || widget in bay(edge).widgets) return this
        val freed = with(bays.mapValues { (_, bay) -> bay.copy(widgets = bay.widgets - widget) })
        return freed.at(edge) { it.copy(widgets = it.widgets + widget) }
    }

    /** This setup with [widget] taken off the bar of [edge]. */
    fun removed(
        edge: Edge,
        widget: BayWidget,
    ): LayoutSetup = at(edge) { it.copy(widgets = it.widgets - widget) }

    /** This setup with [widget] moved [by] places on the bar of [edge], when it can go there. */
    fun moved(
        edge: Edge,
        widget: BayWidget,
        by: Int,
    ): LayoutSetup =
        at(edge) { bay ->
            val from = bay.widgets.indexOf(widget)
            val to = from + by
            if (from < 0 || to !in bay.widgets.indices) {
                bay
            } else {
                bay.copy(widgets = bay.widgets.toMutableList().apply { add(to, removeAt(from)) })
            }
        }

    /** This setup with the bar of [edge] changed by [change]. */
    private fun at(
        edge: Edge,
        change: (LayoutBay) -> LayoutBay,
    ): LayoutSetup = with(bays + (edge to change(bay(edge))))

    /** This setup with the given parts in place of its own. */
    fun with(
        bays: Map<Edge, LayoutBay> = this.bays,
        easy: Boolean = this.easy,
        list: Boolean = this.list,
        pad: Boolean = this.pad,
        place: PadPlace = this.place,
    ): LayoutSetup = of(bays, easy, list, pad, place)

    companion object {
        /** The decimals of a free place, as a settings document keeps them. */
        private const val PLACE_STEPS = 10_000.0

        /** The setup of these parts; an edge that [bays] leaves out has a bar that is off. */
        fun of(
            bays: Map<Edge, LayoutBay> = emptyMap(),
            easy: Boolean = true,
            list: Boolean = false,
            pad: Boolean = true,
            place: PadPlace = PadPlace.FIRST,
        ): LayoutSetup {
            val held = mutableSetOf<BayWidget>()
            return LayoutSetup(
                bays =
                    Edge.entries.associateWith { edge ->
                        val bay = bays[edge] ?: LayoutBay()
                        bay.copy(
                            width = bay.width.takeIf { edge.side },
                            widgets = bay.widgets.filter { it.fits(edge) && held.add(it) },
                        )
                    },
                easy = easy,
                list = list,
                pad = pad,
                place = PadPlace(rounded(place.x), rounded(place.y)),
            )
        }

        /**
         * The default layout of a window of [size]: in landscape a left sidebar with the logo and
         * the workspaces, in portrait no bar and the button that lists the workspaces.
         */
        fun defaultFor(size: ScreenSize): LayoutSetup = defaultFor(size.landscape, size.width)

        /** The default layout in [landscape] or in portrait, with a sidebar as in a window [screen] wide. */
        fun defaultFor(
            landscape: Boolean,
            screen: Int,
        ): LayoutSetup =
            if (landscape) {
                val widgets = listOf(BayWidget.Logo, BayWidget.Workspaces)
                of(mapOf(Edge.Left to LayoutBay(on = true, BayWidth.firstFor(screen), widgets)))
            } else {
                of(list = true)
            }

        private fun rounded(axis: PadAxis): PadAxis =
            when (axis) {
                PadAxis.Start, PadAxis.End -> axis
                is PadAxis.Free -> PadAxis.Free(((axis.share * PLACE_STEPS).roundToLong() / PLACE_STEPS).toFloat())
            }
    }
}

/** What a window shows: the [setup] of its layout, with the bars of the edges in [away] put away. */
data class ShownLayout(
    val setup: LayoutSetup,
    val away: Set<Edge> = emptySet(),
) {
    /** Whether the bar of [edge] takes room on screen. */
    fun standing(edge: Edge): Boolean = setup.bay(edge).on && edge !in away

    /** The bars that are on and put away. */
    val collapsed: List<Edge> get() = Edge.entries.filter { setup.bay(it).on && it in away }

    /**
     * The width each standing sidebar is drawn at in a window [screen] dp wide. While the two
     * leave the workspace less than [WORKSPACE_MIN], the wider one is drawn narrow, the right one
     * first when they are equal.
     */
    fun drawnWidths(screen: Float): Map<Edge, BayWidth> {
        val widths =
            listOf(Edge.Left, Edge.Right)
                .filter(::standing)
                .associateWith { setup.width(it, screen.toInt()) }
                .toMutableMap()
        while (screen - widths.values.sumOf { it.dp + LINE } < WORKSPACE_MIN) {
            val wider = widths.filterValues { it != BayWidth.Narrow }.maxWithOrNull(WIDER) ?: break
            widths[wider.key] = BayWidth.Narrow
        }
        return widths
    }

    companion object {
        /** The line between a bar and the workspace, outside the bar's size, in dp. */
        const val LINE = 1

        /** The least width the sidebars leave the workspace while one can be drawn narrower, in dp. */
        const val WORKSPACE_MIN = 160

        /** Orders sidebars by width, and the right one after the left one of the same width. */
        private val WIDER = compareBy<Map.Entry<Edge, BayWidth>>({ it.value.dp }, { it.key })
    }
}

/** A layout: its [setup] under a [name]. The [id] stays when either changes. */
data class Layout(
    val id: String,
    val name: String,
    val setup: LayoutSetup,
) {
    /** The text this layout is stored as. It is made once, when it is first asked for. */
    val json: String by lazy { SettingsJson.layout(this).toString() }

    companion object {
        /** A layout with an id no other has. */
        fun new(
            name: String,
            setup: LayoutSetup,
        ): Layout = Layout(UUID.randomUUID().toString(), name, setup)
    }
}

/**
 * The active layout that windows of [size] show, and the edges whose bars are put away there. A
 * size the window came to later has a higher [met].
 */
data class SizeChoice(
    val size: ScreenSize,
    val layoutId: String,
    val collapsed: Set<Edge> = emptySet(),
    val met: Int = 0,
)

/**
 * The layouts, and which one each screen size shows. A size picks among the [active] ones, at most
 * [MAX_ACTIVE]; the [spare] ones are only kept, the newest first. [sizes] has the size used last
 * first. Before the window has rested at its first size there is no active layout.
 *
 * A window at a size without a choice shows the nearest one's layout for now. The bars put away there
 * are [passing]: no size has them, and they are not kept ([sameKept]). They are gone when the window
 * gets another size or another layout, and the size takes them over when it is given the layout.
 */
data class Layouts(
    val active: List<Layout> = emptyList(),
    val spare: List<Layout> = emptyList(),
    val sizes: List<SizeChoice> = emptyList(),
    val passing: SizeChoice? = null,
) {
    init {
        require(active.size <= MAX_ACTIVE) { "${active.size} active layouts" }
        val ids = (active + spare).map { it.id }
        require(ids.distinct().size == ids.size) { "two layouts have one id" }
        val choices = active.map { it.id }
        require((sizes + listOfNotNull(passing)).all { it.layoutId in choices }) {
            "a size shows a layout that is not active"
        }
    }

    /** Whether [other] is the same but for the [passing] part, which is not kept. */
    fun sameKept(other: Layouts): Boolean = active == other.active && spare == other.spare && sizes == other.sizes

    /** Whether there are so many spare layouts that the pages ask to delete some. */
    val manySpare: Boolean get() = spare.size >= MANY_SPARE

    /** The choice made for [size], or for the nearest size within the slack; null for a size that is new. */
    fun match(size: ScreenSize): SizeChoice? =
        sizes.filter { it.size.near(size) }.minByOrNull { it.size.distance(size) }

    /** The choice a window of [size] shows: for a new size, the nearest one's. Null when no size has one. */
    fun inUse(size: ScreenSize): SizeChoice? = match(size) ?: sizes.minByOrNull { it.size.distance(size) }

    /** The layout a window of [size] shows, or null before there is an active one. */
    fun layout(size: ScreenSize): Layout? {
        val choice = inUse(size) ?: return active.firstOrNull()
        return active.first { it.id == choice.layoutId }
    }

    /** What a window of [size] shows. Before there is an active layout, that is the default one for it. */
    fun shown(size: ScreenSize): ShownLayout =
        ShownLayout(layout(size)?.setup ?: LayoutSetup.defaultFor(size), away(size))

    /** The edges whose bars are put away in a window of [size]. */
    private fun away(size: ScreenSize): Set<Edge> {
        val here = passing?.takeIf { it.size.near(size) && it.layoutId == layout(size)?.id }
        return (match(size) ?: here ?: inUse(size))?.collapsed.orEmpty()
    }

    /** These layouts with [passing] as far as it still holds: its size has no choice and shows its layout. */
    fun withPassing(passing: SizeChoice?): Layouts {
        val holds = passing != null && match(passing.size) == null && layout(passing.size)?.id == passing.layoutId
        return copy(passing = passing.takeIf { holds })
    }

    /** These layouts in a window that has [size] now, whether or not it stays there. */
    fun cameTo(size: ScreenSize): Layouts =
        if (passing == null || passing.size.near(size)) this else copy(passing = null)

    /** The active or spare layout with [id], or null when there is none. */
    fun find(id: String): Layout? = (active + spare).firstOrNull { it.id == id }

    /** The sizes that show the layout [layoutId], the one used last first. */
    fun sizesOf(layoutId: String): List<ScreenSize> = sizes.filter { it.layoutId == layoutId }.map { it.size }

    /**
     * The size the picture of [layout] is drawn at: that of the [window] while it is on screen
     * there or no size shows it, and otherwise the size that showed it last.
     */
    fun pictureSize(
        layout: Layout,
        window: ScreenSize,
    ): ScreenSize = if (layout == layout(window)) window else sizesOf(layout.id).firstOrNull() ?: window

    /** The choices in the order the window first came to their sizes. */
    val sizesAsMet: List<SizeChoice> get() = sizes.sortedBy { it.met }

    /**
     * These layouts once the window has come to rest at [size]. With no active layout yet, the
     * default one is made for it and called [name]. A size that has a choice becomes the one used
     * last. Any other is left for the user to answer.
     */
    fun rested(
        size: ScreenSize,
        name: String,
    ): Layouts {
        if (active.isEmpty()) {
            val layout = Layout.new(name, LayoutSetup.defaultFor(size))
            return copy(active = listOf(layout), sizes = listOf(SizeChoice(size, layout.id)))
        }
        val here = cameTo(size)
        val known = match(size) ?: return here
        return here.copy(sizes = listOf(known) + (sizes - known))
    }

    /**
     * These layouts with the active layout [layoutId] shown at [size]. A size that shows it already,
     * by choice or while it has none, keeps the bars as they are; another layout has every bar open.
     */
    fun choose(
        size: ScreenSize,
        layoutId: String,
    ): Layouts {
        if (active.none { it.id == layoutId }) return this
        val known = match(size)
        if (known?.layoutId == layoutId) return this
        val next =
            if (known == null) {
                val collapsed = if (layout(size)?.id == layoutId) away(size) else emptySet()
                listOf(SizeChoice(size, layoutId, collapsed, nextMet())) + sizes
            } else {
                sizes.map { if (it == known) SizeChoice(known.size, layoutId, met = known.met) else it }
            }
        return copy(sizes = next).withPassing(passing)
    }

    /**
     * The name for a new layout that would be called [name]: when a layout has the name already, with
     * a number after it, as [numbered] writes one. The numbers go from 2 on, or on from the one the
     * name ends with ([NUMBERED]). A long [name] is cut so that the number fits in [MAX_NAME].
     */
    fun freeName(
        name: String,
        numbered: (name: String, number: Int) -> String,
    ): String {
        val taken = (active + spare).mapTo(mutableSetOf()) { it.name }
        if (name !in taken) return name
        val ended = NUMBERED.matchEntire(name)?.groupValues
        val base = ended?.get(1) ?: name
        return generateSequence((ended?.get(2)?.toInt() ?: 1) + 1) { it + 1 }
            .map { number ->
                val over = lengthOf(numbered(base, number)) - MAX_NAME
                numbered(if (over > 0) base.cutTo(lengthOf(base) - over) else base, number)
            }.first { it !in taken }
    }

    /**
     * These layouts with the default one of [size] shown there: an active layout that holds the
     * same, or else a new active one called [name]. With no place for a new one nothing changes.
     */
    fun chooseDefault(
        size: ScreenSize,
        name: String,
    ): Layouts {
        val setup = LayoutSetup.defaultFor(size)
        active.firstOrNull { it.setup == setup }?.let { return choose(size, it.id) }
        if (active.size >= MAX_ACTIVE) return this
        val layout = Layout.new(name, setup)
        return copy(active = active + layout).choose(size, layout.id)
    }

    /**
     * These layouts with what the layout [layoutId] holds changed by [change], at every size that
     * shows it. A bar that is off is not put away: turned on again, it is open.
     */
    fun changed(
        layoutId: String,
        change: (LayoutSetup) -> LayoutSetup,
    ): Layouts {
        val layout = find(layoutId) ?: return this
        val setup = change(layout.setup)
        return edited(layoutId) { it.copy(setup = setup) }.put(layoutId) { edges ->
            edges.filterTo(mutableSetOf()) { setup.bay(it).on }
        }
    }

    /** These layouts with what the layout on screen in a window of [size] holds changed by [change]. */
    fun changedAt(
        size: ScreenSize,
        change: (LayoutSetup) -> LayoutSetup,
    ): Layouts = layout(size)?.let { changed(it.id, change) } ?: this

    /**
     * These layouts with the bar of [edge] put away or opened where a window of [size] shows it, when
     * it is on. While the size has no choice that is only [passing].
     */
    fun toggled(
        size: ScreenSize,
        edge: Edge,
    ): Layouts {
        val layout = layout(size)?.takeIf { it.setup.bay(edge).on } ?: return this
        val away = away(size)
        val collapsed = if (edge in away) away - edge else away + edge
        val choice = match(size) ?: return copy(passing = SizeChoice(size, layout.id, collapsed))
        return copy(sizes = sizes.map { if (it == choice) it.copy(collapsed = collapsed) else it })
    }

    /** These layouts with the layout [layoutId] called [name]. */
    fun renamed(
        layoutId: String,
        name: String,
    ): Layouts = edited(layoutId) { it.copy(name = name) }

    /**
     * These layouts with the active layout [layoutId] on top of the spare ones, unless it is on
     * screen in the [window]. The sizes that showed it are new again.
     */
    fun toSpare(
        layoutId: String,
        window: ScreenSize,
    ): Layouts {
        val layout = active.firstOrNull { it.id == layoutId } ?: return this
        if (layout == layout(window)) return this
        return copy(
            active = active - layout,
            spare = listOf(layout) + spare,
            sizes = sizes.filter { it.layoutId != layoutId },
            passing = null,
        ).withPassing(passing)
    }

    /**
     * These layouts with the spare layout [layoutId] active. While no more can be active it takes
     * the place of the active one [replacing], which becomes spare as [toSpare] makes it; without
     * one that can give up its place nothing changes.
     */
    fun toActive(
        layoutId: String,
        window: ScreenSize,
        replacing: String? = null,
    ): Layouts {
        val layout = spare.firstOrNull { it.id == layoutId } ?: return this
        if (active.size < MAX_ACTIVE) return copy(active = active + layout, spare = spare - layout)
        val at = active.indexOfFirst { it.id == replacing }
        if (at < 0) return this
        val freed = toSpare(active[at].id, window)
        if (freed == this) return this
        return freed.copy(
            active = freed.active.take(at) + layout + freed.active.drop(at),
            spare = freed.spare - layout,
        )
    }

    /** These layouts with a copy of the layout [layoutId], called [name], on top of the spare ones. */
    fun duplicated(
        layoutId: String,
        name: String,
    ): Layouts = find(layoutId)?.let { withSpares(listOf(Layout.new(name, it.setup))) } ?: this

    /** These layouts without the spare ones of [ids]. An active one stays. */
    fun deleted(ids: Set<String>): Layouts = copy(spare = spare.filter { it.id !in ids })

    /** These layouts with [layouts] on top of the spare ones. */
    fun withSpares(layouts: List<Layout>): Layouts = copy(spare = layouts + spare)

    /** These layouts without the choice of [size], unless it is the size of the [window]. */
    fun forgotten(
        size: ScreenSize,
        window: ScreenSize,
    ): Layouts {
        val known = match(size) ?: return this
        return if (known == match(window)) this else copy(sizes = sizes - known).withPassing(passing)
    }

    /**
     * These layouts with the layout [layoutId] holding [setup], under the name it has. No bar of it is
     * put away. When it holds that already nothing changes.
     */
    fun reset(
        layoutId: String,
        setup: LayoutSetup,
    ): Layouts = if (find(layoutId)?.setup == setup) this else changed(layoutId) { setup }.put(layoutId) { emptySet() }

    /** These layouts with the active or spare layout [layoutId] changed by [change]. */
    private fun edited(
        layoutId: String,
        change: (Layout) -> Layout,
    ): Layouts {
        val edit = { layout: Layout -> if (layout.id == layoutId) change(layout) else layout }
        return copy(active = active.map(edit), spare = spare.map(edit))
    }

    /** The [SizeChoice.met] of a size that is new now. */
    private fun nextMet(): Int = (sizes.maxOfOrNull { it.met } ?: -1) + 1

    /** These layouts with the bars put away where [layoutId] is shown changed by [change]. */
    private fun put(
        layoutId: String,
        change: (Set<Edge>) -> Set<Edge>,
    ): Layouts {
        val put = { at: SizeChoice ->
            if (at.layoutId == layoutId) at.copy(collapsed = change(at.collapsed)) else at
        }
        return copy(sizes = sizes.map(put), passing = passing?.let(put))
    }

    companion object {
        /** The most layouts that can be active. */
        const val MAX_ACTIVE = 5

        /** From how many spare layouts on the pages warn. There is no most: an import may add any number. */
        const val MANY_SPARE = 100

        /** The most characters a name given to a layout has. An imported one can be longer. */
        const val MAX_NAME = 32

        /** The length of [name] in characters, one outside the basic plane counted as one. */
        fun lengthOf(name: String): Int = name.codePointCount(0, name.length)

        /** A name and the number after it, from 2 to 99. Any other number is part of the name. */
        private val NUMBERED = Regex("(.*\\S)\\s+([2-9]|[1-9][0-9])", RegexOption.DOT_MATCHES_ALL)

        /** What reads as one character, however many it is made of, such as a letter with its accents. */
        private val SEEN = Regex("\\X")

        /** As much of this name as [length] characters hold, cut between what reads as characters, without a space at its end. */
        private fun String.cutTo(length: Int): String {
            var held = 0
            return SEEN
                .findAll(this)
                .map { it.value }
                .takeWhile { seen ->
                    held += lengthOf(seen)
                    held <= length
                }.joinToString("")
                .trimEnd()
        }
    }
}
