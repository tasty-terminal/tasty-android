package dev.tasty.android.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** The active and spare layouts, which one a screen size shows, and when two setups are the same. */
class LayoutsTest {
    private val portrait = ScreenSize(360, 800)
    private val landscape = ScreenSize(800, 360)
    private val half = ScreenSize(360, 400, split = true)

    private val left = LayoutBay(on = true, BayWidth.Medium, listOf(BayWidget.Logo))
    private val wide = Layout("wide", "Wide", LayoutSetup.of(mapOf(Edge.Left to left)))
    private val tall = Layout("tall", "Tall", LayoutSetup.of(list = true))
    private val kept = Layout("kept", "Kept", LayoutSetup.of(easy = false))

    /** Portrait shows [tall] and was used last, landscape shows [wide]. */
    private val two =
        Layouts(
            active = listOf(wide, tall),
            spare = listOf(kept),
            sizes = listOf(SizeChoice(portrait, "tall"), SizeChoice(landscape, "wide")),
        )

    private fun free(share: Float) = PadPlace(PadAxis.Start, PadAxis.Free(share))

    @Test
    fun aSetupHasEveryEdge() {
        assertEquals(Edge.entries.toSet(), LayoutSetup.of().bays.keys)
        assertEquals(LayoutSetup.of(), LayoutSetup.of(Edge.entries.associateWith { LayoutBay() }))
        assertEquals(LayoutBay(), LayoutSetup.of().bay(Edge.Top))
    }

    @Test
    fun onlyASidebarHasAWidth() {
        val setup = LayoutSetup.of(Edge.entries.associateWith { LayoutBay(on = true, width = BayWidth.Wide) })
        assertEquals(
            listOf(BayWidth.Wide, BayWidth.Wide, null, null),
            listOf(Edge.Left, Edge.Right, Edge.Top, Edge.Bottom).map { setup.bay(it).width },
        )
        assertEquals(
            LayoutSetup.of(mapOf(Edge.Top to LayoutBay(on = true))),
            LayoutSetup.of(mapOf(Edge.Top to LayoutBay(on = true, width = BayWidth.Narrow))),
        )
    }

    @Test
    fun aPlaceHasFourDecimals() {
        assertEquals(LayoutSetup.of(place = free(0.33331f)), LayoutSetup.of(place = free(0.33334f)))
        assertNotEquals(LayoutSetup.of(place = free(0.3333f)), LayoutSetup.of(place = free(0.3334f)))
        assertEquals(free(0.3333f), LayoutSetup.of(place = free(0.33331f)).place)
        assertEquals(PadPlace(PadAxis.End, PadAxis.Free(0.5f)), LayoutSetup.of().place)
    }

    @Test
    fun aWidgetStandsOnceAndWhereItFits() {
        val setup =
            LayoutSetup.of(
                mapOf(
                    Edge.Top to LayoutBay(widgets = listOf(BayWidget.Logo, BayWidget.Workspaces, BayWidget.Buttons)),
                    Edge.Left to LayoutBay(widgets = listOf(BayWidget.Logo, BayWidget.Logo)),
                ),
            )
        assertEquals(listOf(BayWidget.Logo), setup.bay(Edge.Left).widgets)
        assertEquals(listOf(BayWidget.Buttons), setup.bay(Edge.Top).widgets)
    }

    @Test
    fun aChangedSetupIsInTheSameForm() {
        val setup = LayoutSetup.of().with(mapOf(Edge.Top to LayoutBay(width = BayWidth.Wide)), place = free(0.33331f))
        assertEquals(LayoutSetup.of(place = free(0.3333f)), setup)
        assertEquals(setup, setup.with())
    }

    @Test
    fun theOrderOfTheWidgetsAndABarThatIsOffCount() {
        fun setup(vararg widgets: BayWidget) = LayoutSetup.of(mapOf(Edge.Left to LayoutBay(widgets = widgets.toList())))
        assertNotEquals(
            setup(BayWidget.Logo, BayWidget.Workspaces),
            setup(BayWidget.Workspaces, BayWidget.Logo),
        )
        assertNotEquals(setup(), setup(BayWidget.Logo))
    }

    @Test
    fun theDefaultsAreTheOnesOfTheOldScreenSizes() {
        for (size in listOf(portrait, landscape, ScreenSize(500, 400), ScreenSize(400, 400))) {
            val setup = LayoutSetup.defaultFor(size)
            val old = SizeSetup.defaultFor(size)
            for (edge in Edge.entries) {
                val bay = old.bay(edge)
                assertEquals(LayoutBay(bay.on, bay.width, bay.widgets), setup.bay(edge))
            }
            assertEquals(listOf(old.easy, old.list, old.pad), listOf(setup.easy, setup.list, setup.pad))
            assertEquals(old.place, setup.place)
        }
    }

    @Test
    fun partsThatDoNotFitTogetherAreRefused() {
        val six = List(Layouts.MAX_ACTIVE + 1) { wide.copy(id = "$it") }
        assertEquals(Layouts.MAX_ACTIVE, Layouts(active = six.drop(1)).active.size)
        assertThrows(IllegalArgumentException::class.java) { Layouts(active = six) }
        assertThrows(IllegalArgumentException::class.java) { Layouts(listOf(wide), listOf(kept.copy(id = "wide"))) }
        assertThrows(IllegalArgumentException::class.java) { two.copy(sizes = listOf(SizeChoice(half, "kept"))) }
    }

    @Test
    fun theFirstSizeGetsTheDefaultLayoutUnderTheGivenName() {
        val first = Layouts(spare = listOf(kept)).rested(landscape, "Landscape layout")
        val layout = first.active.single()
        assertEquals("Landscape layout", layout.name)
        assertEquals(LayoutSetup.defaultFor(landscape), layout.setup)
        assertEquals(listOf(SizeChoice(landscape, layout.id)), first.sizes)
        assertEquals(listOf(kept), first.spare)
        assertNotEquals(
            layout.id,
            Layouts()
                .rested(landscape, "Landscape layout")
                .active
                .single()
                .id,
        )
    }

    @Test
    fun aSizeTheWindowRestsAtIsTheOneUsedLastAndANewOneIsNotKept() {
        val turned = two.rested(landscape, "unused")
        assertEquals(listOf(landscape, portrait), turned.sizes.map { it.size })
        assertEquals(two.active, turned.active)
        assertEquals(two, two.rested(portrait, "unused"))
        assertEquals(two, two.rested(half, "unused"))
        val noSize = two.copy(sizes = emptyList())
        assertEquals(noSize, noSize.rested(portrait, "unused"))
    }

    @Test
    fun aSmallDifferenceIsTheSameSize() {
        val slack = ScreenSize.SLACK
        assertEquals(portrait, two.match(ScreenSize(360 + slack, 800 - slack))?.size)
        assertNull(two.match(ScreenSize(361 + slack, 800)))
        val close = ScreenSize(360 + slack, 800)
        val both = two.copy(sizes = two.sizes + SizeChoice(close, "wide"))
        assertEquals(close, both.match(ScreenSize(359 + slack, 800))?.size)
    }

    @Test
    fun aNewSizeShowsTheNearestOnesLayout() {
        assertEquals(tall, two.layout(portrait))
        assertEquals(wide, two.layout(landscape))
        assertEquals(wide, two.layout(ScreenSize(700, 360)))
        assertEquals(tall, two.layout(ScreenSize(400, 700)))
        assertNull(Layouts(spare = listOf(kept)).layout(portrait))
        assertEquals(wide, two.copy(sizes = emptyList()).layout(portrait))
    }

    @Test
    fun aChosenLayoutStartsWithEveryBarOpen() {
        val away = two.toggled(landscape, Edge.Left).choose(landscape, "wide")
        assertEquals(two, away)
        val shared = two.choose(landscape, "tall")
        assertEquals(tall, shared.layout(landscape))
        assertEquals(two.sizes.map { it.size }, shared.sizes.map { it.size })
    }

    @Test
    fun aNewSizeThatIsAnsweredIsKeptAndOnlyAnActiveLayoutCanBeChosen() {
        val three = two.choose(half, "wide")
        assertEquals(SizeChoice(half, "wide"), three.sizes.first())
        assertEquals(two.sizes, three.sizes.drop(1))
        assertEquals(two, two.choose(half, "kept"))
        assertEquals(two, two.choose(half, "nothing"))
    }

    @Test
    fun aChangeShowsAtEverySizeWithTheLayout() {
        val shared = two.choose(half, "wide").changed("wide") { it.with(pad = false) }
        assertEquals(false, shared.layout(half)?.setup?.pad)
        assertEquals(false, shared.layout(landscape)?.setup?.pad)
        assertEquals(tall, shared.layout(portrait))
        assertEquals("Wide", shared.layout(half)?.name)
        assertEquals(two, two.changed("kept") { it.with(pad = false) })
    }

    @Test
    fun aBarIsPutAwayAtOneSizeOnly() {
        val shared = two.choose(half, "wide").toggled(landscape, Edge.Left)
        assertEquals(setOf(Edge.Left), shared.match(landscape)?.collapsed)
        assertEquals(emptySet<Edge>(), shared.match(half)?.collapsed)
        assertEquals(two.active, shared.active)
        assertEquals(two.choose(half, "wide"), shared.toggled(landscape, Edge.Left))
        // A bar that is off, and no size to keep it for.
        assertEquals(two, two.toggled(landscape, Edge.Right))
        assertEquals(Layouts(), Layouts().toggled(landscape, Edge.Left))
    }

    @Test
    fun aBarTurnedOffAndOnAgainIsOpen() {
        fun Layouts.left(on: Boolean) = changed("wide") { it.with(it.bays + (Edge.Left to left.copy(on = on))) }
        val away = two.toggled(landscape, Edge.Left)
        assertEquals(away, away.left(on = true))
        assertEquals(two, away.left(on = false).left(on = true))
    }

    @Test
    fun importedLayoutsGoOnTopOfTheSpareOnes() {
        val more = two.withSpares(listOf(kept.copy(id = "a"), kept.copy(id = "b")))
        assertEquals(listOf("a", "b", "kept"), more.spare.map { it.id })
        assertEquals(two, more.copy(spare = two.spare))
        val many = Layouts().withSpares(List(200) { kept.copy(id = "$it") })
        assertEquals(200, many.spare.size)
        assertThrows(IllegalArgumentException::class.java) { two.withSpares(listOf(wide)) }
    }

    @Test
    fun aForgottenSizeIsNewAgainUnlessTheWindowHasIt() {
        val left = two.forgotten(landscape, window = portrait)
        assertNull(left.match(landscape))
        assertEquals(two.active, left.active)
        assertEquals(two, two.forgotten(landscape, window = landscape))
        assertEquals(two, two.forgotten(landscape, window = ScreenSize(790, 360)))
        assertEquals(two, two.forgotten(half, window = portrait))
    }

    @Test
    fun aLayoutThatIsResetKeepsItsNameAndOpensItsBars() {
        val away = two.toggled(landscape, Edge.Left)
        val reset = away.reset("wide", landscape)
        assertEquals(wide.copy(setup = LayoutSetup.defaultFor(landscape)), reset.layout(landscape))
        assertEquals(two.sizes, reset.sizes)
        assertEquals(tall, reset.layout(portrait))
        assertEquals(LayoutSetup.defaultFor(portrait), two.reset("wide", portrait).layout(landscape)?.setup)
        assertEquals(two, two.reset("kept", portrait))
        assertEquals(two.spare, reset.spare)
    }
}
