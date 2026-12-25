package dev.tasty.android.ui.settings

import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.BayWidth
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.Layout
import dev.tasty.android.settings.LayoutBay
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.PadAxis
import dev.tasty.android.settings.PadPlace
import dev.tasty.android.settings.QuickEntry
import dev.tasty.android.settings.ScreenSize
import dev.tasty.android.settings.SizeChoice
import dev.tasty.android.settings.firstControls
import dev.tasty.android.ui.NewSizePopup
import dev.tasty.android.ui.ScreenShots.shot
import dev.tasty.android.ui.SettingsScreen
import dev.tasty.android.ui.theme.TastyTheme
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

/**
 * Saves the pages and popups of the layouts as screenshots ([dev.tasty.android.ui.ScreenShots]) with
 * one set of layouts, in whatever window and language the device has, to look at beside the design.
 */
@RunWith(AndroidJUnit4::class)
class LayoutShotsTest {
    @get:Rule
    val rule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val settings = AppSettings.of(context)

    private val window: ScreenSize by lazy {
        val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val density = context.resources.displayMetrics.density
        ScreenSize((bounds.width() / density).roundToInt(), (bounds.height() / density).roundToInt())
    }
    private val turned get() = ScreenSize(window.height, window.width)
    private val half = ScreenSize(360, 312, split = true)

    private fun text(id: Int) = context.getString(id)

    private fun bay(
        vararg widgets: BayWidget,
        width: BayWidth? = BayWidth.Narrow,
    ) = LayoutBay(on = true, width, widgets.toList())

    private val upright get() = Layout("1", text(R.string.layout_name_portrait), LayoutSetup.defaultFor(false, 360))
    private val across get() = Layout("2", text(R.string.layout_name_landscape), LayoutSetup.defaultFor(true, 800))
    private val desk =
        Layout(
            "3",
            "Desk",
            LayoutSetup.of(
                mapOf(
                    Edge.Left to bay(BayWidget.Logo, BayWidget.Workspaces, width = BayWidth.Medium),
                    Edge.Bottom to bay(BayWidget.Buttons),
                ),
                pad = false,
            ),
        )
    private val both =
        Layout(
            "4",
            "Both sidebars",
            LayoutSetup.of(
                mapOf(Edge.Left to bay(BayWidget.Workspaces), Edge.Right to bay(BayWidget.Logo, BayWidget.Buttons)),
                pad = false,
            ),
        )
    private val oneHand =
        Layout(
            "5",
            "One hand",
            LayoutSetup.of(mapOf(Edge.Bottom to bay(BayWidget.Logo, BayWidget.Buttons)), list = true),
        )
    private val threeBars =
        Layout(
            "6",
            "Three bars",
            LayoutSetup.of(
                mapOf(
                    Edge.Left to bay(BayWidget.Workspaces),
                    Edge.Top to bay(BayWidget.Logo),
                    Edge.Bottom to bay(BayWidget.Buttons),
                ),
            ),
        )

    /** Five active layouts, three sizes and [spare] ones. The window shows the first with the split one. */
    private fun five(spare: List<Layout>) =
        Layouts(
            active = listOf(upright, across, desk, both, oneHand),
            spare = spare,
            sizes = listOf(SizeChoice(window, "1"), SizeChoice(turned, "2", met = 1), SizeChoice(half, "1", met = 2)),
        )

    private val spares
        get() =
            listOf(
                desk.copy(id = "a", name = "Desk 2"),
                upright.copy(id = "b", name = "${upright.name} 2"),
                threeBars,
                both.copy(id = "c", name = "Both sidebars 2"),
                across.copy(id = "d", name = "${across.name} 2"),
            )

    private fun open(layouts: Layouts) {
        settings.updateLayouts { layouts }
        rule.setContent {
            TastyTheme(darkTheme = true) {
                SettingsScreen(onClose = {}, modifier = Modifier.windowInsetsPadding(WindowInsets.statusBars))
            }
        }
    }

    /** Taps [name] on the page. */
    private fun tap(name: String) {
        if (rule.onAllNodesWithText(name).fetchSemanticsNodes().isEmpty()) {
            rule.onNode(hasScrollAction()).performScrollToNode(hasText(name))
        }
        rule.onAllNodesWithText(name).onFirst().performClick()
        rule.waitForIdle()
    }

    /** Taps [name] in the popup over the page, which may have the same name. */
    private fun pick(name: String) {
        val scrollers = rule.onAllNodes(hasScrollAction())
        if (scrollers.fetchSemanticsNodes().size > 1) scrollers.onLast().performScrollToNode(hasText(name))
        rule.onAllNodesWithText(name).onLast().performClick()
        rule.waitForIdle()
    }

    /** Shows the top of the page, where the layouts are listed before the sizes that show them. */
    private fun toTop() {
        rule.onNode(hasScrollAction()).performScrollToIndex(0)
        rule.waitForIdle()
    }

    private fun tap(id: Int) = tap(text(id))

    private fun back() {
        rule.onNodeWithContentDescription(text(R.string.page_back)).performClick()
        rule.waitForIdle()
    }

    @Before
    @After
    fun firstSetup() {
        settings.firstControls()
        settings.updateLayouts { Layouts() }
    }

    @Test
    fun aNewInstall() {
        open(Layouts(active = listOf(upright), sizes = listOf(SizeChoice(window, "1"))))
        shot("s-root")
        tap(R.string.size_title)
        shot("s-layouts-one")
        tap(R.string.layout_spare)
        shot("s-spare-none")
    }

    @Test
    fun theLayoutsAndOneOfThem() {
        open(five(spares))
        tap(R.string.size_title)
        shot("s-layouts-five")
        tap(turned.numbers)
        shot("s-size-list")
        pick(across.name)
        toTop()
        tap(upright.name)
        shot("s-layout-now")
        tap(R.string.layout_delete)
        shot("s-layout-now-end")
        back()
        toTop()
        tap(across.name)
        shot("s-layout-active")
        tap(R.string.layout_name)
        shot("s-rename")
        tap(R.string.btn_cancel)
        tap(R.string.layout_to_spare)
        shot("s-to-spare")
        tap(R.string.btn_cancel)
        tap(R.string.size_reset)
        shot("s-reset")
    }

    @Test
    fun theSpareLayouts() {
        settings.updateEasy {
            it.copy(buttons = List(5) { QuickEntry.Run(AppAction.ToggleFloatingKeys) })
        }
        open(five(spares))
        tap(R.string.size_title)
        tap(R.string.layout_spare)
        shot("s-spare")
        tap(threeBars.name)
        shot("s-layout-spare")
        tap(R.string.layout_to_active)
        shot("s-swap")
        pick(both.name)
        tap(R.string.layout_duplicate)
        shot("s-duplicated")
    }

    @Test
    fun selectingSpareLayouts() {
        open(five(spares))
        tap(R.string.size_title)
        tap(R.string.layout_spare)
        rule.onNodeWithContentDescription(text(R.string.layout_pick)).performClick()
        rule.waitForIdle()
        for (name in listOf("Desk 2", "${upright.name} 2", "${across.name} 2")) tap(name)
        shot("s-spare-picked")
        tap(R.string.layout_delete)
        shot("s-spare-delete")
        pick(text(R.string.layout_delete))
        shot("s-spare-deleted")
    }

    @Test
    fun theBaysOfALayout() {
        open(Layouts(active = listOf(across, threeBars), sizes = listOf(SizeChoice(window, "2"))))
        tap(R.string.size_title)
        tap(across.name)
        tap(R.string.bay_left)
        shot("s-bay")
        tap(R.string.bay_width)
        shot("s-bay-width")
        pick(text(R.string.bay_medium))
        tap(R.string.bay_add)
        shot("s-bay-add")
        pick(text(R.string.a11y_easy))
        rule.onAllNodesWithContentDescription(text(R.string.qa_row_actions)).onFirst().performClick()
        rule.waitForIdle()
        shot("s-bay-more")
        tap(R.string.qa_move_down)
        back()
        tap(R.string.bay_top)
        shot("s-bay-off")
        back()
        back()
        tap(threeBars.name)
        tap(R.string.bay_top)
        tap(R.string.bay_add)
        shot("s-bay-add-top")
    }

    @Test
    fun manySpareLayouts() {
        open(five(List(128) { desk.copy(id = "m$it", name = "Desk $it") }))
        shot("s-root-many")
        tap(R.string.size_title)
        shot("s-layouts-many")
    }

    @Test
    fun theActionsThatShowAndHide() {
        settings.updateEasy { it.copy(buttons = listOf(QuickEntry.Run(AppAction.ToggleFloatingKeys))) }
        open(five(emptyList()))
        tap(R.string.settings_accessibility)
        shot("s-a11y")
        tap(R.string.a11y_buttons)
        tap(R.string.pad_toggle)
        shot("s-button-pad")
        tap(R.string.qa_action)
        shot("s-actions")
    }

    private fun ask(layouts: Layouts) {
        settings.updateLayouts { layouts }
        rule.setContent {
            TastyTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) {
                    NewSizePopup(window, layouts, settings, onDismiss = {})
                }
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun aNewSizeWithOneLayout() {
        val other = if (window.landscape) upright else across
        ask(Layouts(active = listOf(other), sizes = listOf(SizeChoice(turned, other.id))))
        shot("s-new")
    }

    @Test
    fun aNewSizeWithFive() {
        val all = five(emptyList())
        // None has the defaults of a size.
        val active = all.active.map { if (it.id in setOf("1", "2")) it.copy(setup = threeBars.setup) else it }
        ask(all.copy(active = active, sizes = listOf(SizeChoice(turned, "2"))))
        shot("s-new-full")
    }

    /** The question of a phone on its side in what a keyboard leaves of it, in dp. */
    @Test
    fun aNewSizeInAShortArea() {
        val wide = ScreenSize(800, 360)
        val five = List(Layouts.MAX_ACTIVE) { (if (it == 0) upright else desk).copy(id = "$it", name = "Desk $it") }
        val questions = listOf(listOf(upright, across.copy(setup = desk.setup)), five).map { Layouts(active = it) }
        var free by mutableStateOf(SHORT.first())
        var asked by mutableStateOf(questions.first())
        rule.setContent {
            TastyTheme(darkTheme = true) {
                Box(Modifier.windowInsetsPadding(WindowInsets.statusBars).fillMaxWidth().height(free.dp)) {
                    key(free, asked) { NewSizePopup(wide, asked, settings, onDismiss = {}) }
                }
            }
        }
        for (question in questions) {
            for (height in SHORT) {
                asked = question
                free = height
                rule.waitForIdle()
                shot("s-new-${question.active.size}-$height")
            }
        }
    }

    /** Opens the page of the spare layout [layout] and its list of defaults. */
    private fun resetOf(
        layout: Layout,
        layouts: Layouts,
    ) {
        open(layouts)
        tap(R.string.size_title)
        tap(layout.name)
        tap(R.string.size_reset)
    }

    @Test
    fun theDefaultsTurnedForAnUprightWindow() {
        val now = SizeChoice(window, "1")
        resetOf(across, Layouts(active = listOf(upright, across), sizes = listOf(now)))
        shot("s-reset-turned")
    }

    @Test
    fun theDefaultsForANarrowSplit() {
        val sizes = listOf(SizeChoice(window, "1"), SizeChoice(half, "2", met = 1))
        resetOf(across, Layouts(active = listOf(upright, across), sizes = sizes))
        shot("s-reset-narrow")
    }

    @Test
    fun copiesOfANumberedAndOfALongName() {
        val long = desk.copy(id = "l", name = "Tablets on a stand by the window")
        open(five(listOf(desk.copy(id = "a", name = "Desk 2"), long)))
        tap(R.string.size_title)
        tap(R.string.layout_spare)
        tap("Desk 2")
        tap(R.string.layout_duplicate)
        shot("s-duplicated-number")
        back()
        tap(long.name)
        tap(R.string.layout_duplicate)
        shot("s-duplicated-long")
    }

    @Test
    fun theFloatingKeysInACorner() {
        val moved = oneHand.copy(setup = oneHand.setup.with(place = PadPlace(PadAxis.Start, PadAxis.End)))
        settings.updateEasy { it.copy(buttons = List(5) { QuickEntry.Run(AppAction.ToggleFloatingKeys) }) }
        open(Layouts(active = listOf(upright, moved), sizes = listOf(SizeChoice(window, "1"))))
        tap(R.string.size_title)
        shot("s-layouts-corner")
        tap(moved.name)
        shot("s-layout-corner")
    }

    /** Saves [name] with the finger on the row called [row]. */
    private fun pressed(
        name: String,
        row: String,
    ) {
        val node = rule.onAllNodesWithText(row).onLast()
        node.performTouchInput { down(center) }
        rule.mainClock.advanceTimeBy(PRESS_MS)
        shot(name)
        node.performTouchInput { cancel() }
        rule.waitForIdle()
    }

    @Test
    fun rowsUnderAFinger() {
        open(five(List(128) { desk.copy(id = "m$it", name = "Desk $it") }))
        pressed("s-root-many-pressed", text(R.string.size_title))
        tap(R.string.size_title)
        toTop()
        rule.onNode(hasScrollAction()).performScrollToNode(hasText(upright.name))
        pressed("s-layouts-pressed", upright.name)
        tap(upright.name)
        rule.onNode(hasScrollAction()).performScrollToNode(hasText(text(R.string.pad_name)))
        pressed("s-layout-pressed", text(R.string.pad_name))
    }

    @Test
    fun aSizeGoesWithItsLayout() {
        val sizes = listOf(SizeChoice(window, "1"), SizeChoice(turned, "2", met = 1), SizeChoice(half, "1", met = 2))
        open(Layouts(active = listOf(upright, across), sizes = sizes))
        tap(R.string.size_title)
        tap(across.name)
        tap(R.string.layout_to_spare)
        pick(text(R.string.layout_to_spare))
        back()
        toTop()
        shot("s-layouts-size-gone")
    }

    @Test
    fun allSpareLayoutsSelected() {
        open(five(spares))
        tap(R.string.size_title)
        tap(R.string.layout_spare)
        rule.onNodeWithContentDescription(text(R.string.layout_pick)).performClick()
        rule.waitForIdle()
        shot("s-spare-none-picked")
        for (layout in spares) tap(layout.name)
        toTop()
        shot("s-spare-all")
    }

    @Test
    fun aBayThatIsOffAndOneThatIsHidden() {
        val off =
            LayoutSetup.of(
                mapOf(Edge.Left to bay(BayWidget.Logo, BayWidget.Workspaces, width = BayWidth.Medium).copy(on = false)),
            )
        val hidden = LayoutSetup.of(mapOf(Edge.Bottom to bay(BayWidget.Logo, BayWidget.Buttons)), easy = false)
        val layouts = listOf(across.copy(setup = off), oneHand.copy(setup = hidden))
        open(Layouts(active = layouts, sizes = listOf(SizeChoice(window, "2"))))
        tap(R.string.size_title)
        tap(across.name)
        tap(R.string.bay_left)
        shot("s-bay-off-kept")
        back()
        back()
        toTop()
        tap(oneHand.name)
        tap(R.string.bay_bottom)
        shot("s-bay-hidden")
    }

    @Test
    fun theEndOfTheActions() {
        settings.updateEasy { it.copy(buttons = listOf(QuickEntry.Run(AppAction.ToggleFloatingKeys))) }
        open(five(emptyList()))
        tap(R.string.settings_accessibility)
        tap(R.string.a11y_buttons)
        tap(R.string.pad_toggle)
        tap(R.string.qa_action)
        rule.onAllNodes(hasScrollAction()).onLast().performTouchInput { repeat(FLINGS) { swipeUp() } }
        rule.waitForIdle()
        shot("s-actions-end")
    }

    /** The question for [size] in an area of the size [area], in dp. */
    private fun askIn(
        area: Pair<Int, Int>,
        size: ScreenSize,
        layouts: Layouts,
    ) {
        val first = asked == null
        asked = Asked(area, size, layouts)
        if (first) {
            rule.setContent {
                TastyTheme(darkTheme = true) {
                    val now = checkNotNull(asked)
                    val room = Modifier.width(now.area.first.dp).height(now.area.second.dp)
                    Box(Modifier.windowInsetsPadding(WindowInsets.statusBars)) {
                        Box(room) { key(now) { NewSizePopup(now.size, now.layouts, settings, onDismiss = {}) } }
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private data class Asked(
        val area: Pair<Int, Int>,
        val size: ScreenSize,
        val layouts: Layouts,
    )

    private var asked by mutableStateOf<Asked?>(null)

    @Test
    fun aNewSizeInOtherAreas() {
        val tall = ScreenSize(360, 720)
        askIn(360 to 480, tall, Layouts(active = listOf(across)))
        shot("s-new-tall")
        pressed("s-new-defaults-pressed", text(R.string.size_defaults_portrait))
        askIn(360 to 480, tall.copy(height = 719), Layouts(active = listOf(across)))
        pressed("s-new-layout-pressed", across.name)
        val both = listOf(upright.copy(setup = LayoutSetup.defaultFor(false, 360)), across)
        askIn(360 to 720 - KEYBOARD_UPRIGHT, tall, Layouts(active = both))
        shot("s-new-keyboard-upright")
        val full = five(emptyList()).active
        askIn(360 to 312, half, Layouts(active = full))
        shot("s-new-split-five")
        rule.onAllNodes(hasScrollAction()).onLast().performTouchInput { repeat(FLINGS) { swipeUp() } }
        rule.waitForIdle()
        shot("s-new-split-five-end")
        askIn(800 to 90, ScreenSize(800, 360), Layouts(active = full))
        rule.onAllNodes(hasScrollAction()).onLast().performTouchInput { repeat(FLINGS) { swipeUp() } }
        rule.waitForIdle()
        shot("s-new-row-end")
    }

    private companion object {
        const val PRESS_MS = 300L
        const val FLINGS = 6

        /** What a keyboard takes of an upright phone, in dp. */
        const val KEYBOARD_UPRIGHT = 280

        /** The heights over the keyboard that the design shows, in dp. */
        val SHORT = listOf(160, 126, 90)
    }
}
