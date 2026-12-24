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
    fun theDefaultsFollowTheOrientationAndTheWidth() {
        val wide = LayoutSetup.defaultFor(landscape)
        assertEquals(listOf(Edge.Left), Edge.entries.filter { wide.bay(it).on })
        val widgets = listOf(BayWidget.Logo, BayWidget.Workspaces)
        assertEquals(LayoutBay(on = true, BayWidth.Medium, widgets), wide.bay(Edge.Left))
        assertEquals(LayoutSetup.of(wide.bays), wide)
        assertEquals(BayWidth.Narrow, LayoutSetup.defaultFor(ScreenSize(599, 400)).bay(Edge.Left).width)
        assertEquals(BayWidth.Medium, LayoutSetup.defaultFor(ScreenSize(600, 400)).bay(Edge.Left).width)
        assertEquals(LayoutSetup.of(list = true), LayoutSetup.defaultFor(portrait))
        assertEquals(LayoutSetup.defaultFor(portrait), LayoutSetup.defaultFor(ScreenSize(400, 400)))
    }

    @Test
    fun aWidgetMovesToTheBarItIsAddedTo() {
        val setup =
            LayoutSetup
                .of()
                .turned(Edge.Left, on = true, screen = 360)
                .turned(Edge.Top, on = true, screen = 360)
                .added(Edge.Left, BayWidget.Logo)
                .added(Edge.Left, BayWidget.Workspaces)
        assertEquals(Edge.Left, setup.bayOf(BayWidget.Logo))
        val moved = setup.added(Edge.Top, BayWidget.Logo).added(Edge.Top, BayWidget.Workspaces)
        assertEquals(listOf(BayWidget.Workspaces), moved.bay(Edge.Left).widgets)
        assertEquals(listOf(BayWidget.Logo), moved.bay(Edge.Top).widgets)
        assertEquals(
            listOf(BayWidget.Workspaces, BayWidget.Logo),
            setup.moved(Edge.Left, BayWidget.Logo, 1).bay(Edge.Left).widgets,
        )
        assertEquals(setup, setup.moved(Edge.Left, BayWidget.Logo, -1))
        assertEquals(listOf(BayWidget.Workspaces), setup.removed(Edge.Left, BayWidget.Logo).bay(Edge.Left).widgets)
    }

    @Test
    fun aSidebarGetsItsWidthTheFirstTimeItIsOnAndKeepsWhatItHoldsWhileOff() {
        val on = LayoutSetup.of().turned(Edge.Left, on = true, screen = 360).added(Edge.Left, BayWidget.Logo)
        assertEquals(BayWidth.Narrow, on.bay(Edge.Left).width)
        val medium = LayoutSetup.of().turned(Edge.Left, on = true, screen = 600)
        assertEquals(BayWidth.Medium, medium.bay(Edge.Left).width)
        assertEquals(LayoutSetup.of(), LayoutSetup.of().turned(Edge.Left, on = false, screen = 360))
        val off = on.widened(Edge.Left, BayWidth.Wide).turned(Edge.Left, on = false, screen = 360)
        assertNull(off.bayOf(BayWidget.Logo))
        assertEquals(LayoutBay(false, BayWidth.Wide, listOf(BayWidget.Logo)), off.bay(Edge.Left))
        assertEquals(BayWidth.Wide, off.turned(Edge.Left, on = true, screen = 360).bay(Edge.Left).width)
    }

    @Test
    fun sidebarsAreDrawnNarrowWhileTheyLeaveTooLittle() {
        fun two(
            left: BayWidth,
            right: BayWidth,
        ) = ShownLayout(
            LayoutSetup.of(
                mapOf(
                    Edge.Left to LayoutBay(on = true, width = left),
                    Edge.Right to LayoutBay(on = true, width = right),
                ),
            ),
        )

        val both = two(BayWidth.Medium, BayWidth.Medium)
        assertEquals(mapOf(Edge.Left to BayWidth.Medium, Edge.Right to BayWidth.Narrow), both.drawnWidths(371f))
        assertEquals(mapOf(Edge.Left to BayWidth.Narrow, Edge.Right to BayWidth.Narrow), both.drawnWidths(360f))
        assertEquals(mapOf(Edge.Left to BayWidth.Medium, Edge.Right to BayWidth.Medium), both.drawnWidths(482f))
        assertEquals(BayWidth.Narrow, two(BayWidth.Wide, BayWidth.Medium).drawnWidths(400f)[Edge.Left])
        assertEquals(2, two(BayWidth.Wide, BayWidth.Wide).drawnWidths(100f).size)
        val away = both.copy(away = setOf(Edge.Left, Edge.Right))
        assertEquals(emptyMap<Edge, BayWidth>(), away.drawnWidths(360f))
        // A window can be measured with no width at first.
        assertEquals(emptyMap<Edge, BayWidth>(), ShownLayout(LayoutSetup.of()).drawnWidths(0f))
    }

    @Test
    fun aBarPutAwayStillHoldsItsWidgets() {
        val shown = two.toggled(landscape, Edge.Left).shown(landscape)
        assertEquals(listOf(Edge.Left), shown.collapsed)
        assertEquals(false, shown.standing(Edge.Left))
        assertEquals(Edge.Left, shown.setup.bayOf(BayWidget.Logo))
        assertEquals(ShownLayout(tall.setup), two.shown(portrait))
        assertEquals(ShownLayout(LayoutSetup.defaultFor(landscape)), Layouts().shown(landscape))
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
    fun choosingTheLayoutASizeHasChangesNothing() {
        val away = two.toggled(landscape, Edge.Left)
        assertEquals(setOf(Edge.Left), away.match(landscape)?.collapsed)
        assertEquals(away, away.choose(landscape, "wide"))
    }

    @Test
    fun anotherLayoutStartsWithEveryBarOpen() {
        val shared = two.toggled(landscape, Edge.Left).choose(landscape, "tall")
        assertEquals(emptySet<Edge>(), shared.match(landscape)?.collapsed)
        assertEquals(two, shared.choose(landscape, "wide"))
        assertEquals(tall, shared.layout(landscape))
        assertEquals(two.sizes.map { it.size }, shared.sizes.map { it.size })
    }

    @Test
    fun aNewSizeThatIsAnsweredIsKeptAndOnlyAnActiveLayoutCanBeChosen() {
        val three = two.choose(half, "wide")
        assertEquals(SizeChoice(half, "wide", met = 1), three.sizes.first())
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
        assertEquals(two, two.changed("nothing") { it.with(pad = false) })
        val spare = two.changed("kept") { it.with(pad = false) }
        assertEquals(listOf(kept.copy(setup = kept.setup.with(pad = false))), spare.spare)
        assertEquals(two, spare.copy(spare = two.spare))
        assertEquals(two.changed("wide") { it.with(pad = false) }, two.changedAt(landscape) { it.with(pad = false) })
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
    fun aBarPutAwayBeforeTheSizeIsAnsweredChangesNoSize() {
        val near = ScreenSize(700, 360)
        val away = two.toggled(near, Edge.Left)
        assertEquals(setOf(Edge.Left), away.shown(near).away)
        assertEquals(two.sizes, away.sizes)
        assertEquals(emptySet<Edge>(), away.shown(landscape).away)
        assertEquals(emptySet<Edge>(), away.toggled(near, Edge.Left).shown(near).away)
        // It starts from what the nearest size has away, and opens it here only.
        val before = two.toggled(landscape, Edge.Left)
        val open = before.toggled(near, Edge.Left)
        assertEquals(emptySet<Edge>(), open.shown(near).away)
        assertEquals(before.sizes, open.sizes)
        // The same after the choice of every size was forgotten.
        val none = two.forgotten(landscape, near).forgotten(portrait, near).toggled(near, Edge.Left)
        assertEquals(emptyList<SizeChoice>(), none.sizes)
        assertEquals(setOf(Edge.Left), none.shown(near).away)
    }

    @Test
    fun theAnswerKeepsWhatWasPutAwayWhenItIsTheLayoutOnScreen() {
        val near = ScreenSize(700, 360)
        val away = two.toggled(near, Edge.Left)
        val same = away.choose(near, "wide")
        assertEquals(setOf(Edge.Left), same.match(near)?.collapsed)
        assertEquals(two.sizes, same.sizes.drop(1))
        assertEquals(emptySet<Edge>(), away.choose(near, "tall").match(near)?.collapsed)
        assertEquals(emptySet<Edge>(), away.chooseDefault(near, "New").match(near)?.collapsed)
        val none = two.forgotten(landscape, near).forgotten(portrait, near).toggled(near, Edge.Left)
        assertEquals(setOf(Edge.Left), none.choose(near, "wide").match(near)?.collapsed)
    }

    @Test
    fun whatWasPutAwayBeforeTheAnswerIsGoneAtAnotherSize() {
        val near = ScreenSize(700, 360)
        val away = two.toggled(near, Edge.Left)
        assertEquals(setOf(Edge.Left), away.rested(near, "unused").shown(near).away)
        assertEquals(setOf(Edge.Left), away.shown(ScreenSize(690, 360)).away)
        assertEquals(two, away.rested(landscape, "unused").rested(portrait, "unused"))
        assertEquals(two, away.rested(ScreenSize(600, 360), "unused"))
    }

    @Test
    fun whatWasPutAwayBeforeTheAnswerFollowsTheLayoutOnScreen() {
        val near = ScreenSize(700, 360)
        val away = two.toggled(near, Edge.Left)
        assertEquals(setOf(Edge.Left), away.changed("wide") { it.with(pad = false) }.shown(near).away)
        assertEquals(emptySet<Edge>(), away.reset("wide", LayoutSetup.defaultFor(landscape)).shown(near).away)

        fun Layouts.left(on: Boolean) = changed("wide") { it.with(it.bays + (Edge.Left to left.copy(on = on))) }
        assertEquals(
            emptySet<Edge>(),
            away
                .left(on = false)
                .left(on = true)
                .shown(near)
                .away,
        )
        // The nearest size gets another layout, and then this one again.
        val other = away.choose(landscape, "tall")
        assertEquals(ShownLayout(tall.setup), other.shown(near))
        assertEquals(two, other.choose(landscape, "wide"))
        // The layout on screen is spare from here on, for a window of another size.
        assertEquals(listOf("wide", "kept"), away.toSpare("wide", window = portrait).spare.map { it.id })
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
        val reset = away.reset("wide", LayoutSetup.defaultFor(landscape))
        assertEquals(wide.copy(setup = LayoutSetup.defaultFor(landscape)), reset.layout(landscape))
        assertEquals(two.sizes, reset.sizes)
        assertEquals(tall, reset.layout(portrait))
        val upright = LayoutSetup.defaultFor(portrait)
        assertEquals(upright, two.reset("wide", upright).layout(landscape)?.setup)
        val spare = two.reset("kept", LayoutSetup.defaultFor(portrait))
        assertEquals(listOf(kept.copy(setup = LayoutSetup.defaultFor(portrait))), spare.spare)
        assertEquals(two, spare.copy(spare = two.spare))
        assertEquals(two.spare, reset.spare)
    }

    @Test
    fun resettingToWhatALayoutHoldsChangesNothing() {
        val away = two.toggled(landscape, Edge.Left).toggled(ScreenSize(700, 360), Edge.Left)
        assertEquals(away, away.reset("wide", wide.setup))
        assertEquals(two, two.reset("nothing", wide.setup))
    }

    @Test
    fun aNumberAtTheEndOfANameGoesOn() {
        val numbered = { name: String, number: Int -> "$name $number" }

        fun copyOf(
            name: String,
            vararg taken: String,
        ) = Layouts(spare = (listOf(name) + taken).map { Layout(it, it, kept.setup) }).freeName(name, numbered)
        assertEquals("Desk 3", copyOf("Desk 2"))
        assertEquals("Desk 4", copyOf("Desk 2", "Desk 3"))
        assertEquals("Desk 100", copyOf("Desk 99"))
        // Another number is part of the name.
        assertEquals("Desk 1 2", copyOf("Desk 1"))
        assertEquals("Desk 02 2", copyOf("Desk 02"))
        assertEquals("Desk 100 2", copyOf("Desk 100"))
        assertEquals("Phone 2026 2", copyOf("Phone 2026"))
        assertEquals("Desk2 2", copyOf("Desk2"))
        assertEquals("2 2", copyOf("2"))
        // An active layout takes its name too.
        assertEquals(
            "Wide 4",
            two
                .copy(
                    spare = listOf(kept.copy(name = "Wide 3"), kept.copy(id = "b", name = "Wide 2")),
                ).freeName("Wide 2", numbered),
        )
    }

    @Test
    fun aLongNameIsCutBeforeItsNumberAndBetweenCharacters() {
        val numbered = { name: String, number: Int -> "$name $number" }

        fun copyOf(name: String) = Layouts(spare = listOf(kept.copy(name = name))).freeName(name, numbered)
        assertEquals("Tablets on a stand by the wind 2", copyOf("Tablets on a stand by the window"))
        assertEquals("a".repeat(30) + " 3", copyOf("a".repeat(30) + " 2"))
        assertEquals("a".repeat(29) + " 10", copyOf("a".repeat(30) + " 9"))
        // The space at the cut goes, and no sign says that it was cut.
        assertEquals("a".repeat(29) + " 2", copyOf("a".repeat(29) + " bcd"))
        // An e with its accent, two code points, is not parted.
        val accent = "e\u0301"
        assertEquals("a".repeat(29) + " 2", copyOf("a".repeat(29) + accent + "a"))
        assertEquals("a".repeat(28) + accent + " 2", copyOf("a".repeat(28) + accent + "aa"))
        // Nor is a family joined from five code points, or a hand from two with the color of its skin.
        for (seen in listOf("\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67", "\uD83D\uDC4D\uD83C\uDFFD")) {
            val before = "a".repeat(30 - Layouts.lengthOf(seen))
            assertEquals("$before$seen 2", copyOf(before + seen + "aa"))
            assertEquals("${before}a 2", copyOf(before + "a" + seen + "a"))
        }
        // An imported name can be longer.
        assertEquals("가".repeat(30) + " 2", copyOf("가".repeat(200)))
    }

    @Test
    fun aNewSizeGivenTheLayoutOnScreenKeepsItsBarsAndAnotherOneOpensThem() {
        val near = ScreenSize(700, 360)
        val away = two.toggled(landscape, Edge.Left)
        assertEquals(setOf(Edge.Left), away.choose(near, "wide").match(near)?.collapsed)
        assertEquals(emptySet<Edge>(), away.choose(near, "tall").match(near)?.collapsed)
        assertEquals(emptySet<Edge>(), away.choose(landscape, "tall").match(landscape)?.collapsed)
    }

    @Test
    fun theDefaultsOfANewSizeAreANewActiveLayout() {
        val square = ScreenSize(400, 420)
        val three = two.copy(active = listOf(wide), sizes = emptyList()).chooseDefault(square, "Portrait layout")
        assertEquals("Portrait layout", three.layout(square)?.name)
        assertEquals(LayoutSetup.defaultFor(square), three.layout(square)?.setup)
        assertEquals(listOf("wide"), three.active.dropLast(1).map { it.id })
    }

    @Test
    fun defaultsThatAnActiveLayoutHoldsAreNotMadeAgain() {
        // [tall] has the portrait defaults under another name.
        val same = two.chooseDefault(half, "Portrait layout")
        assertEquals(two.active, same.active)
        assertEquals(tall, same.layout(half))
    }

    @Test
    fun withFiveActiveLayoutsOnlyOneOfThemCanBeChosen() {
        val five = Layouts(List(Layouts.MAX_ACTIVE) { Layout("$it", "$it", wide.setup.with(list = it % 2 == 0)) })
        assertEquals(five, five.chooseDefault(portrait, "Portrait layout"))
        assertEquals("3", five.choose(portrait, "3").layout(portrait)?.id)
        val same = five.changed("4") { LayoutSetup.defaultFor(portrait) }
        assertEquals("4", same.chooseDefault(portrait, "Portrait layout").layout(portrait)?.id)
    }

    @Test
    fun theSizesKeepTheOrderTheyWereMet() {
        val three = two.choose(half, "wide").rested(landscape, "unused").rested(portrait, "unused")
        assertEquals(listOf(portrait, landscape, half), three.sizes.map { it.size })
        assertEquals(half, three.sizesAsMet.last().size)
        val again = three.choose(half, "tall").forgotten(landscape, portrait).choose(landscape, "wide")
        assertEquals(listOf(portrait, half, landscape), again.sizesAsMet.map { it.size })
        assertEquals(listOf(portrait, half), again.sizesOf("tall"))
    }

    @Test
    fun aPictureIsDrawnAtTheWindowOrAtTheSizeThatShowedTheLayoutLast() {
        val three = two.choose(half, "wide").rested(landscape, "unused").rested(portrait, "unused")
        assertEquals(portrait, three.pictureSize(tall, window = portrait))
        assertEquals(landscape, three.pictureSize(wide, window = portrait))
        assertEquals(half, three.pictureSize(wide, window = half))
        assertEquals(portrait, three.pictureSize(kept, window = portrait))
    }

    @Test
    fun aNameThatIsTakenGetsANumberAndStaysInItsLength() {
        val numbered = { name: String, number: Int -> "$name $number" }
        assertEquals("Desk", two.freeName("Desk", numbered))
        assertEquals("Wide 2", two.freeName("Wide", numbered))
        // A spare layout takes its name too.
        val more = two.copy(spare = listOf(kept.copy(name = "Wide 2")))
        assertEquals("Wide 3", more.freeName("Wide", numbered))
        val long = "가".repeat(Layouts.MAX_NAME)
        val full = two.copy(spare = listOf(kept.copy(name = long)))
        assertEquals("가".repeat(Layouts.MAX_NAME - 2) + " 2", full.freeName(long, numbered))
        val faces = "\uD83D\uDE00".repeat(Layouts.MAX_NAME + 5)
        val cut = two.copy(spare = listOf(kept.copy(name = faces))).freeName(faces, numbered)
        assertEquals("\uD83D\uDE00".repeat(Layouts.MAX_NAME - 2) + " 2", cut)
        assertEquals(Layouts.MAX_NAME, Layouts.lengthOf(cut))
    }

    /** Five active layouts: portrait shows "0" and was used last, landscape and half show "1", no size the others. */
    private val five =
        Layouts(
            active = List(Layouts.MAX_ACTIVE) { Layout("$it", "Layout $it", wide.setup.with(list = it % 2 == 0)) },
            spare = listOf(kept),
            sizes =
                listOf(
                    SizeChoice(portrait, "0"),
                    SizeChoice(landscape, "1", met = 1),
                    SizeChoice(half, "1", met = 2),
                ),
        )

    @Test
    fun aLayoutMadeSpareGoesOnTopAndItsSizesAreNewAgain() {
        val next = two.toSpare("wide", window = portrait)
        assertEquals(listOf(tall), next.active)
        assertEquals(listOf(wide, kept), next.spare)
        assertNull(next.match(landscape))
        assertEquals(portrait, next.sizes.single().size)
    }

    @Test
    fun theLayoutOnScreenStaysActive() {
        assertEquals(two, two.toSpare("tall", window = portrait))
        // A new size shows the nearest one's layout, so that one is on screen too.
        assertEquals(two, two.toSpare("wide", window = ScreenSize(700, 360)))
        assertEquals(two, two.toSpare("kept", window = portrait))
        val one = two.toSpare("wide", window = portrait)
        assertEquals(one, one.toSpare("tall", window = landscape))
    }

    @Test
    fun aSpareLayoutBecomesActiveWhileThereIsAPlace() {
        val next = two.toActive("kept", window = portrait)
        assertEquals(listOf(wide, tall, kept), next.active)
        assertEquals(emptyList<Layout>(), next.spare)
        assertEquals(two.sizes, next.sizes)
        assertEquals(two, two.toActive("wide", window = portrait))
    }

    @Test
    fun withFiveActiveASpareOneTakesThePlaceOfAnother() {
        assertEquals(five, five.toActive("kept", window = portrait))
        val next = five.toActive("kept", window = portrait, replacing = "1")
        assertEquals(listOf("0", "kept", "2", "3", "4"), next.active.map { it.id })
        assertEquals(listOf("1"), next.spare.map { it.id })
        assertEquals(listOf(portrait), next.sizes.map { it.size })
        assertEquals(five.sizes, five.toActive("kept", window = portrait, replacing = "3").sizes)
        // The one on screen keeps its place.
        assertEquals(five, five.toActive("kept", window = portrait, replacing = "0"))
        assertEquals(five, five.toActive("kept", window = portrait, replacing = "nothing"))
    }

    @Test
    fun aCopyIsSpareAlsoWithFiveActive() {
        val next = five.duplicated("1", "Layout 1 2")
        val copy = next.spare.first()
        assertEquals("Layout 1 2", copy.name)
        assertEquals(five.find("1")?.setup, copy.setup)
        assertNotEquals("1", copy.id)
        assertEquals(five, next.copy(spare = five.spare))
        val again = five.duplicated("kept", "Kept 2").spare.first()
        assertEquals(kept.setup, again.setup)
        assertEquals(five, five.duplicated("nothing", "Copy"))
    }

    @Test
    fun onlySpareLayoutsAreDeleted() {
        val more = two.withSpares(listOf(kept.copy(id = "a"), kept.copy(id = "b")))
        val next = more.deleted(setOf("a", "kept", "wide"))
        assertEquals(listOf("b"), next.spare.map { it.id })
        assertEquals(two.active, next.active)
    }

    @Test
    fun aNameIsChangedInBothLists() {
        assertEquals("Desk", two.renamed("tall", "Desk").layout(portrait)?.name)
        val spare = two.renamed("kept", "Wide").spare.single()
        assertEquals(kept.copy(name = "Wide"), spare)
    }

    @Test
    fun aHundredSpareLayoutsAreMany() {
        fun spare(count: Int) = Layouts(spare = List(count) { kept.copy(id = "$it") })
        assertEquals(false, spare(99).manySpare)
        assertEquals(true, spare(100).manySpare)
        assertEquals(false, spare(100).deleted(setOf("7")).manySpare)
        assertEquals(true, spare(99).withSpares(listOf(kept)).manySpare)
    }
}
