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
        fun defaultFor(size: ScreenSize): LayoutSetup =
            if (size.landscape) {
                val widgets = listOf(BayWidget.Logo, BayWidget.Workspaces)
                of(mapOf(Edge.Left to LayoutBay(on = true, BayWidth.firstFor(size.width), widgets)))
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

/** A layout: its [setup] under a [name]. The [id] stays when either changes. */
data class Layout(
    val id: String,
    val name: String,
    val setup: LayoutSetup,
) {
    companion object {
        /** A layout with an id no other has. */
        fun new(
            name: String,
            setup: LayoutSetup,
        ): Layout = Layout(UUID.randomUUID().toString(), name, setup)
    }
}

/** The active layout that windows of [size] show, and the edges whose bars are put away there. */
data class SizeChoice(
    val size: ScreenSize,
    val layoutId: String,
    val collapsed: Set<Edge> = emptySet(),
)

/**
 * The layouts, and which one each screen size shows. A size picks among the [active] ones, at most
 * [MAX_ACTIVE]; the [spare] ones are only kept, the newest first. [sizes] has the size used last
 * first. Before the window has rested at its first size there is no active layout.
 */
data class Layouts(
    val active: List<Layout> = emptyList(),
    val spare: List<Layout> = emptyList(),
    val sizes: List<SizeChoice> = emptyList(),
) {
    init {
        require(active.size <= MAX_ACTIVE) { "${active.size} active layouts" }
        val ids = (active + spare).map { it.id }
        require(ids.distinct().size == ids.size) { "two layouts have one id" }
        val choices = active.map { it.id }
        require(sizes.all { it.layoutId in choices }) { "a size shows a layout that is not active" }
    }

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
        val known = match(size) ?: return this
        return copy(sizes = listOf(known) + (sizes - known))
    }

    /** These layouts with the active layout [layoutId] shown at [size], with no bar put away. */
    fun choose(
        size: ScreenSize,
        layoutId: String,
    ): Layouts {
        if (active.none { it.id == layoutId }) return this
        val known = match(size) ?: return copy(sizes = listOf(SizeChoice(size, layoutId)) + sizes)
        return copy(sizes = sizes.map { if (it == known) SizeChoice(known.size, layoutId) else it })
    }

    /**
     * These layouts with what the active layout [layoutId] holds changed by [change], at every size
     * that shows it. A bar that is off is not put away: turned on again, it is open.
     */
    fun changed(
        layoutId: String,
        change: (LayoutSetup) -> LayoutSetup,
    ): Layouts {
        val layout = active.firstOrNull { it.id == layoutId } ?: return this
        val setup = change(layout.setup)
        return copy(
            active = active.map { if (it.id == layoutId) it.copy(setup = setup) else it },
            sizes = put(layoutId) { edges -> edges.filterTo(mutableSetOf()) { setup.bay(it).on } },
        )
    }

    /** These layouts with the bar of [edge] put away or opened where a window of [size] shows it, when it is on. */
    fun toggled(
        size: ScreenSize,
        edge: Edge,
    ): Layouts {
        val choice = inUse(size) ?: return this
        if (layout(size)?.setup?.bay(edge)?.on != true) return this
        val collapsed = if (edge in choice.collapsed) choice.collapsed - edge else choice.collapsed + edge
        return copy(sizes = sizes.map { if (it == choice) it.copy(collapsed = collapsed) else it })
    }

    /** These layouts with [layouts] on top of the spare ones. */
    fun withSpares(layouts: List<Layout>): Layouts = copy(spare = layouts + spare)

    /** These layouts without the choice of [size], unless it is the size of the [window]. */
    fun forgotten(
        size: ScreenSize,
        window: ScreenSize,
    ): Layouts {
        val known = match(size) ?: return this
        return if (known == match(window)) this else copy(sizes = sizes - known)
    }

    /**
     * These layouts with the active layout [layoutId] holding the default of a window of [size],
     * under the name it has. No bar of it is put away.
     */
    fun reset(
        layoutId: String,
        size: ScreenSize,
    ): Layouts {
        val next = changed(layoutId) { LayoutSetup.defaultFor(size) }
        return next.copy(sizes = next.put(layoutId) { emptySet() })
    }

    /** The choices, with the bars put away where [layoutId] is shown changed by [change]. */
    private fun put(
        layoutId: String,
        change: (Set<Edge>) -> Set<Edge>,
    ): List<SizeChoice> = sizes.map { if (it.layoutId == layoutId) it.copy(collapsed = change(it.collapsed)) else it }

    companion object {
        /** The most layouts that can be active. */
        const val MAX_ACTIVE = 5
    }
}
