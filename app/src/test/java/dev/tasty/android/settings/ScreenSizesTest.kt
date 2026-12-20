package dev.tasty.android.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The screen sizes: which settings a size shows, how a new one gets its own or another's, and the bays of one. */
class ScreenSizesTest {
    private val portrait = ScreenSize(360, 800)
    private val landscape = ScreenSize(800, 360)
    private val half = ScreenSize(360, 400, split = true)
    private val one = ScreenSizes().rested(portrait)

    private val noPad = { setup: SizeSetup -> setup.copy(pad = false) }

    @Test
    fun theFirstSizeIsKeptWithWhatWasSetBefore() {
        val before = ScreenSizes(first = SizeSetup(easy = false))
        assertFalse(before.setup(portrait).easy)
        val kept = before.changed(portrait, noPad).rested(portrait)
        assertEquals(SizeSetup(easy = false, pad = false), kept.entries.single().setup)
        assertEquals(portrait, kept.last)
    }

    @Test
    fun withNothingSetBeforeTheFirstSizeHasTheDefaultLayout() {
        val wide =
            ScreenSizes()
                .rested(landscape)
                .entries
                .single()
                .setup
        assertEquals(listOf(BayWidget.Logo, BayWidget.Workspaces), wide.bay(Edge.Left).widgets)
        assertEquals(listOf(Edge.Left), Edge.entries.filter { wide.bay(it).on })
        assertFalse(wide.list)
        val tall = one.entries.single().setup
        assertTrue(tall.list)
        assertEquals(emptyMap<Edge, Bay>(), tall.bays)
        assertEquals(wide, ScreenSizes().setup(landscape))
    }

    @Test
    fun theDefaultLayoutCanBeTakenForANewSizeAndForAKnownOne() {
        val changed = one.changed(portrait, noPad)
        val two = changed.defaulted(landscape)
        assertTrue(two.own(landscape))
        assertEquals(SizeSetup.defaultFor(landscape), two.setup(landscape))
        assertFalse(two.setup(portrait).pad)
        assertEquals(SizeSetup.defaultFor(portrait), two.defaulted(portrait).setup(portrait))
        val shared = one.shared(half, portrait).defaulted(half)
        assertTrue(shared.own(half))
    }

    @Test
    fun aSmallDifferenceIsTheSameSize() {
        assertTrue(one.known(ScreenSize(360 + ScreenSize.SLACK, 800 - ScreenSize.SLACK)))
        assertFalse(one.known(ScreenSize(361 + ScreenSize.SLACK, 800)))
        assertFalse(one.known(landscape))
    }

    @Test
    fun aNewSizeShowsTheNearestOnesSettingsAndIsNotKept() {
        val two = one.setUp(landscape).changed(landscape, noPad)
        assertFalse(two.setup(ScreenSize(700, 360)).pad)
        assertTrue(two.setup(half).pad)
        assertEquals(two, two.rested(half))
    }

    @Test
    fun aSizeSetUpStartsAsACopyAndIsItsOwn() {
        val two = one.changed(portrait, noPad).setUp(landscape)
        assertFalse(two.setup(landscape).pad)
        val changed = two.changed(landscape) { it.copy(easy = false) }
        assertTrue(changed.setup(portrait).easy)
        assertFalse(changed.setup(landscape).easy)
        assertEquals(two, two.setUp(landscape))
    }

    @Test
    fun aSharedSizeFollowsTheOtherUntilItIsSetUp() {
        val shared = one.shared(half, portrait)
        assertFalse(shared.changed(half, noPad).setup(portrait).pad)
        assertTrue(shared.known(half))
        assertFalse(shared.own(half))
        val split = shared.setUp(half).changed(half, noPad)
        assertTrue(split.setup(portrait).pad)
        assertEquals(emptyList<ScreenSize>(), split.entries.first().uses)
    }

    @Test
    fun aNewSizeSharesWithTheSizeBeforeItNotTheNearest() {
        val two = one.setUp(landscape).changed(landscape, noPad).rested(landscape)
        assertEquals(landscape, two.before(half))
        val shared = two.shared(half, checkNotNull(two.before(half)))
        assertFalse(shared.setup(half).pad)
        assertEquals(portrait, one.copy(last = null).before(half))
    }

    @Test
    fun aRemovedSizeIsNewAgainWithTheOnesThatSharedItAndOneAlwaysStays() {
        val three = one.setUp(landscape).shared(half, landscape).rested(half)
        val left = three.removed(landscape)
        assertFalse(left.known(landscape))
        assertFalse(left.known(half))
        assertNull(left.last)
        assertEquals(left, left.removed(portrait))
        assertFalse(three.forgotten(half).known(half))
    }

    @Test
    fun aWidgetMovesToTheBayItIsAddedTo() {
        val setup =
            SizeSetup()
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
    }

    @Test
    fun aBayPutAwayStillHoldsItsWidgetsAndOneThatIsOffDoesNot() {
        val on = SizeSetup().turned(Edge.Left, on = true, screen = 360).added(Edge.Left, BayWidget.Logo)
        val away = on.toggled(Edge.Left)
        assertEquals(listOf(Edge.Left), away.collapsed)
        assertEquals(Edge.Left, away.bayOf(BayWidget.Logo))
        val off = away.turned(Edge.Left, on = false, screen = 360)
        assertNull(off.bayOf(BayWidget.Logo))
        assertEquals(off, off.toggled(Edge.Left))
        assertTrue(off.turned(Edge.Left, on = true, screen = 360).bay(Edge.Left).standing)
        assertEquals(listOf(BayWidget.Logo), off.bay(Edge.Left).widgets)
    }

    @Test
    fun sidebarsAreDrawnNarrowWhileTheyLeaveTooLittle() {
        fun two(
            left: BayWidth,
            right: BayWidth,
        ) = SizeSetup(mapOf(Edge.Left to Bay(on = true, width = left), Edge.Right to Bay(on = true, width = right)))

        val both = two(BayWidth.Medium, BayWidth.Medium)
        assertEquals(mapOf(Edge.Left to BayWidth.Medium, Edge.Right to BayWidth.Narrow), both.drawnWidths(371f))
        assertEquals(mapOf(Edge.Left to BayWidth.Narrow, Edge.Right to BayWidth.Narrow), both.drawnWidths(360f))
        assertEquals(mapOf(Edge.Left to BayWidth.Medium, Edge.Right to BayWidth.Medium), both.drawnWidths(482f))
        assertEquals(BayWidth.Narrow, two(BayWidth.Wide, BayWidth.Medium).drawnWidths(400f)[Edge.Left])
        assertEquals(2, two(BayWidth.Wide, BayWidth.Wide).drawnWidths(100f).size)
        assertEquals(emptyMap<Edge, BayWidth>(), both.toggled(Edge.Left).toggled(Edge.Right).drawnWidths(360f))
        // A window can be measured with no width at first.
        assertEquals(emptyMap<Edge, BayWidth>(), SizeSetup().drawnWidths(0f))
    }

    @Test
    fun aWidthThatLeavesTooLittleIsNotOffered() {
        val setup = SizeSetup().turned(Edge.Left, on = true, screen = 360)
        assertEquals(BayWidth.Narrow, setup.width(Edge.Left, 360))
        assertTrue(setup.leavesRoom(Edge.Left, BayWidth.Medium, 360))
        assertFalse(setup.leavesRoom(Edge.Left, BayWidth.Wide, 360))
        assertFalse(setup.leavesRoom(Edge.Right, BayWidth.Medium, 360))
        assertEquals(BayWidth.Medium, SizeSetup().width(Edge.Left, 600))
    }
}
