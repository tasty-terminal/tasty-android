package dev.tasty.android.ui.settings

import android.view.WindowManager
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.BayWidth
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.IconRef
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.Layout
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.QuickEntry
import dev.tasty.android.settings.ScreenSize
import dev.tasty.android.ui.ScreenShots.shot
import dev.tasty.android.ui.SettingsScreen
import dev.tasty.android.ui.theme.TastyTheme
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

/**
 * Walks the Settings pages on a device: every page goes back by its own back button, the
 * layouts are kept, and each page is saved as a screenshot
 * ([dev.tasty.android.ui.ScreenShots]) for the review of the screens.
 */
@RunWith(AndroidJUnit4::class)
class SettingsPagesTest {
    @get:Rule
    val rule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val settings = AppSettings.of(context)
    private var closed = false

    /** The size of the window the pages are in, as they see it. */
    private val window: ScreenSize by lazy {
        val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val density = context.resources.displayMetrics.density
        ScreenSize((bounds.width() / density).roundToInt(), (bounds.height() / density).roundToInt())
    }

    private fun names(layouts: List<Layout>) = layouts.map { it.name }

    private fun text(id: Int) = context.getString(id)

    private fun open() {
        rule.setContent {
            TastyTheme(darkTheme = true) {
                // Below the status bar, as the workspace places it.
                SettingsScreen(
                    onClose = { closed = true },
                    modifier = Modifier.windowInsetsPadding(WindowInsets.statusBars),
                )
            }
        }
    }

    private fun tap(id: Int) {
        rule.onNodeWithText(text(id)).performClick()
        rule.waitForIdle()
    }

    private fun back() {
        rule.onNodeWithContentDescription(text(R.string.page_back)).performClick()
        rule.waitForIdle()
    }

    @Before
    fun firstSetup() {
        settings.replaceControls(EasyControls.FIRST, FloatingKeys.FIRST, emptyMap())
        settings.updateLayouts { Layouts() }
        settings.keyDraft.value = null
    }

    @After
    fun putBack() {
        settings.replaceControls(EasyControls.FIRST, FloatingKeys.FIRST, emptyMap())
        settings.updateLayouts { Layouts() }
        settings.keyDraft.value = null
    }

    @Test
    fun everyPageGoesBackByItsOwnButton() {
        open()
        shot("settings-root")
        tap(R.string.settings_accessibility)
        shot("settings-a11y")
        tap(R.string.a11y_buttons)
        shot("settings-buttons")
        rule.onNodeWithText(context.getString(R.string.qa_menu_default, 1)).performClick()
        rule.waitForIdle()
        shot("settings-button")
        tap(R.string.qa_menu_items)
        shot("settings-menu")
        back()
        tap(R.string.qa_icon)
        shot("settings-icon")
        back()
        back()
        back()
        back()
        rule.onNodeWithText(text(R.string.settings_general)).assertExists()
        assertFalse(closed)
        back()
        assertTrue(closed)
    }

    /** Two sizes this window cannot have, each with a layout of its own, and [TALL] used last. */
    private fun twoSizes() =
        settings.updateLayouts {
            it.rested(TALL, "Tall").chooseDefault(WIDE, "Wide").rested(TALL, "unused")
        }

    private fun setup(name: String): LayoutSetup =
        settings.layouts.value.active
            .single { it.name == name }
            .setup

    private fun scrollTo(id: Int) {
        rule.onNode(hasScrollAction()).performScrollToNode(hasText(text(id)))
        rule.waitForIdle()
    }

    /** Opens the page of the active layout [name] from Settings. */
    private fun openLayout(name: String) {
        tap(R.string.size_title)
        // The name stands on the row of the layout, then on the rows of the sizes that show it.
        rule.onAllNodesWithText(name)[0].performClick()
        rule.waitForIdle()
    }

    @Test
    fun aLayoutAndItsBaysAreSetAndKept() {
        twoSizes()
        open()
        openLayout("Tall")
        shot("layout")
        tap(R.string.bay_left)
        rule.onNodeWithText(text(R.string.bay_add)).assertIsNotEnabled()
        tap(R.string.bay_use)
        assertEquals(BayWidth.firstFor(window.width), setup("Tall").bay(Edge.Left).width)
        for (widget in listOf(R.string.bay_logo, R.string.bay_workspaces)) {
            tap(R.string.bay_add)
            tap(widget)
        }
        assertEquals(listOf(BayWidget.Logo, BayWidget.Workspaces), setup("Tall").bay(Edge.Left).widgets)
        shot("layout-bay")
        tap(R.string.bay_width)
        shot("layout-bay-width")
        // Every width can be picked, whatever the window leaves room for.
        tap(R.string.bay_wide)
        assertEquals(BayWidth.Wide, setup("Tall").bay(Edge.Left).width)
        back()
        tap(R.string.bay_top)
        tap(R.string.bay_use)
        tap(R.string.bay_add)
        rule.onNodeWithText(text(R.string.bay_workspaces)).assertIsNotEnabled()
        shot("layout-bay-add")
        // Picked here, the logo leaves the sidebar.
        tap(R.string.bay_logo)
        assertEquals(listOf(BayWidget.Workspaces), setup("Tall").bay(Edge.Left).widgets)
        assertEquals(Edge.Top, setup("Tall").bayOf(BayWidget.Logo))
        back()
        shot("layout-edited")
        scrollTo(R.string.a11y_easy)
        tap(R.string.a11y_easy)
        assertFalse(setup("Tall").easy)
        assertTrue(setup("Wide").easy)
    }

    @Test
    fun aLayoutGoesBackToTheDefaultsTheUserPicks() {
        twoSizes()
        open()
        openLayout("Wide")
        val wide = context.getString(R.string.size_named, text(R.string.size_landscape), WIDE.numbers)
        rule.onNodeWithText(context.getString(R.string.layout_shown_for, wide)).assertExists()
        scrollTo(R.string.size_reset)
        tap(R.string.size_reset)
        shot("layout-reset")
        rule.onNodeWithText(text(R.string.size_defaults_landscape)).assertIsSelected()
        tap(R.string.size_defaults_portrait)
        assertEquals(LayoutSetup.defaultFor(TALL), setup("Wide"))
        scrollTo(R.string.size_reset)
        tap(R.string.size_reset)
        tap(R.string.size_defaults_landscape)
        assertEquals(LayoutSetup.defaultFor(WIDE), setup("Wide"))
    }

    @Test
    fun theCheckOfTheDefaultsIsOnTheRowThatWouldChangeNothing() {
        val sidebar = LayoutSetup.defaultFor(WIDE)
        settings.updateLayouts {
            it.rested(TALL, "Tall").withSpares(listOf(Layout("spare", "Spare", sidebar)))
        }
        // Drawn for an upright size, which the row of the landscape defaults turns.
        settings.updateLayouts { all -> all.copy(active = all.active + all.spare, spare = emptyList()) }
        settings.updateLayouts { it.choose(TALL, "spare").toggled(TALL, Edge.Left) }
        val before = settings.layouts.value
        open()
        openLayout("Spare")
        scrollTo(R.string.size_reset)
        tap(R.string.size_reset)
        rule.onNodeWithText(text(R.string.size_defaults_landscape)).assertIsSelected()
        tap(R.string.size_defaults_landscape)
        // Also what is put away stays.
        assertEquals(before, settings.layouts.value)
        scrollTo(R.string.size_reset)
        tap(R.string.size_reset)
        tap(R.string.size_defaults_portrait)
        assertEquals(LayoutSetup.defaultFor(TALL), setup("Spare"))
        assertEquals(
            emptySet<Edge>(),
            settings.layouts.value
                .match(TALL)
                ?.collapsed,
        )
    }

    @Test
    fun aSizePicksAmongTheActiveLayoutsAndIsForgotten() {
        twoSizes()
        open()
        tap(R.string.size_title)
        shot("layouts")
        rule.onNodeWithText(WIDE.numbers).performClick()
        rule.waitForIdle()
        shot("layouts-size")
        rule.onAllNodesWithText("Tall").onLast().performClick()
        rule.waitForIdle()
        val layouts = settings.layouts.value
        assertEquals(layouts.match(TALL)?.layoutId, layouts.match(WIDE)?.layoutId)
        rule.onNodeWithText(text(R.string.layout_unused)).assertExists()
        rule.onNodeWithText(WIDE.numbers).performClick()
        rule.waitForIdle()
        tap(R.string.size_forget)
        assertNull(settings.layouts.value.match(WIDE))
        assertEquals(2, settings.layouts.value.active.size)
        rule.onNodeWithText(WIDE.numbers).assertDoesNotExist()
    }

    @Test
    fun theSizeOfTheWindowIsNotForgotten() {
        settings.updateLayouts { it.rested(window, "Now") }
        open()
        tap(R.string.size_title)
        rule.onNodeWithText(window.numbers).performClick()
        rule.waitForIdle()
        rule.onNodeWithText(text(R.string.size_forget)).assertIsNotEnabled()
        rule.onNodeWithText(text(R.string.size_remove_now)).assertExists()
        shot("layouts-size-now")
    }

    private fun number(
        id: Int,
        count: Int,
    ) = context.resources.getQuantityString(id, count, count)

    /** Five active layouts of which "Tall" is on screen and landscape shows "Wide", with [spare] spare ones. */
    private fun fullSetup(spare: List<String>) {
        twoSizes()
        settings.updateLayouts { all ->
            val more = listOf("Third", "Fourth", "Fifth").map { Layout.new(it, LayoutSetup.of(easy = false)) }
            all.copy(active = all.active + more, spare = spare.map { Layout.new(it, LayoutSetup.of(pad = false)) })
        }
    }

    private fun openSpares() {
        tap(R.string.size_title)
        scrollTo(R.string.layout_spare)
        tap(R.string.layout_spare)
    }

    @Test
    fun aLayoutIsRenamedAndANameThatDoesNotFitIsRefused() {
        twoSizes()
        open()
        openLayout("Wide")
        tap(R.string.layout_name)
        val field = rule.onNode(hasSetTextAction())
        field.performTextReplacement("")
        rule.onNodeWithText(text(R.string.layout_name_empty)).assertExists()
        rule.onNodeWithText(text(R.string.btn_save)).assertIsNotEnabled()
        shot("layout-rename-empty")
        field.performTextReplacement("x".repeat(Layouts.MAX_NAME + 1))
        rule.onNodeWithText(number(R.plurals.name_too_long, Layouts.MAX_NAME)).assertExists()
        rule.onNodeWithText(text(R.string.btn_save)).assertIsNotEnabled()
        shot("layout-rename-long")
        // Another layout has this name already.
        field.performTextReplacement(" Tall ")
        tap(R.string.btn_save)
        val names =
            settings.layouts.value.active
                .map { it.name }
        assertEquals(listOf("Tall", "Tall"), names)
    }

    @Test
    fun aLayoutThatSizesShowAsksBeforeItIsSpare() {
        twoSizes()
        val before = settings.layouts.value
        open()
        openLayout("Wide")
        scrollTo(R.string.layout_to_spare)
        tap(R.string.layout_to_spare)
        rule.onNodeWithText(context.getString(R.string.layout_to_spare_title, "Wide")).assertExists()
        val wide = context.getString(R.string.size_named, text(R.string.size_landscape), WIDE.numbers)
        rule.onNodeWithText(wide).assertExists()
        shot("layout-to-spare")
        tap(R.string.btn_cancel)
        assertEquals(before, settings.layouts.value)
        tap(R.string.layout_to_spare)
        rule.onAllNodesWithText(text(R.string.layout_to_spare)).onLast().performClick()
        rule.waitForIdle()
        assertEquals(listOf("Tall"), names(settings.layouts.value.active))
        assertNull(settings.layouts.value.match(WIDE))
        rule.onNodeWithText(text(R.string.layout_is_spare)).assertExists()
        // No size shows it now, so it is active again at once.
        tap(R.string.layout_to_active)
        assertEquals(listOf("Tall", "Wide"), names(settings.layouts.value.active))
    }

    @Test
    fun theLayoutOnScreenIsNeitherMadeSpareNorDeleted() {
        twoSizes()
        open()
        openLayout("Tall")
        scrollTo(R.string.layout_delete)
        rule.onNodeWithText(text(R.string.layout_to_spare)).assertIsNotEnabled()
        rule.onNodeWithText(text(R.string.layout_to_spare_now)).assertExists()
        rule.onNodeWithText(text(R.string.layout_delete)).assertIsNotEnabled()
        rule.onNodeWithText(text(R.string.layout_delete_active)).assertExists()
        shot("layout-now")
    }

    @Test
    fun withFiveActiveOneGivesUpItsPlace() {
        fullSetup(listOf("Extra"))
        val before = settings.layouts.value
        open()
        openSpares()
        rule.onNodeWithText("Extra").performClick()
        rule.waitForIdle()
        scrollTo(R.string.layout_to_active)
        tap(R.string.layout_to_active)
        rule.onNodeWithText("Tall").assertIsNotEnabled()
        shot("layout-swap")
        // A size shows this one: it asks, and Cancel leaves both as they were.
        rule.onNodeWithText("Wide").performClick()
        rule.waitForIdle()
        shot("layout-swap-ask")
        tap(R.string.btn_cancel)
        assertEquals(before, settings.layouts.value)
        tap(R.string.layout_to_active)
        rule.onNodeWithText("Wide").performClick()
        rule.waitForIdle()
        tap(R.string.layout_to_spare)
        val after = settings.layouts.value
        assertEquals(listOf("Tall", "Extra", "Third", "Fourth", "Fifth"), after.active.map { it.name })
        assertEquals(listOf("Wide"), after.spare.map { it.name })
        assertNull(after.match(WIDE))
        // It is active now, and no size shows it: it moves without a question, and so does the next swap.
        tap(R.string.layout_to_spare)
        assertEquals(listOf("Extra", "Wide"), names(settings.layouts.value.spare))
    }

    @Test
    fun aCopyGoesToTheSpareLayoutsWithANumber() {
        fullSetup(emptyList())
        open()
        openLayout("Third")
        scrollTo(R.string.layout_duplicate)
        tap(R.string.layout_duplicate)
        rule.onNodeWithText(context.getString(R.string.layout_duplicated, "Third 2")).assertIsDisplayed()
        shot("layout-duplicated")
        tap(R.string.layout_duplicate)
        assertEquals(listOf("Third 3", "Third 2"), names(settings.layouts.value.spare))
        assertEquals(Layouts.MAX_ACTIVE, settings.layouts.value.active.size)
    }

    @Test
    fun aSpareLayoutIsDeletedFromItsPage() {
        fullSetup(listOf("Extra", "Other"))
        open()
        openSpares()
        rule.onNodeWithText("Extra").performClick()
        rule.waitForIdle()
        scrollTo(R.string.layout_delete)
        tap(R.string.layout_delete)
        shot("layout-delete")
        rule.onAllNodesWithText(text(R.string.layout_delete)).onLast().performClick()
        rule.waitForIdle()
        assertEquals(listOf("Other"), names(settings.layouts.value.spare))
        rule.onNodeWithText(number(R.plurals.layout_deleted, 1)).assertIsDisplayed()
        rule.onNodeWithText("Other").assertExists()
    }

    @Test
    fun severalSpareLayoutsAreDeletedAtOnce() {
        fullSetup(listOf("A1", "A2", "A3", "A4", "A5"))
        open()
        openSpares()
        shot("spare")
        val select = { rule.onNodeWithContentDescription(text(R.string.layout_pick)).performClick() }
        select()
        rule.waitForIdle()
        rule.onNodeWithText(text(R.string.layout_delete)).assertIsNotEnabled()
        shot("spare-none-picked")
        rule.onNodeWithText("A1").performClick()
        rule.onNodeWithText(number(R.plurals.layout_picked, 1)).assertExists()
        // Going back ends the selecting and stays on the page.
        back()
        rule.onNodeWithText(text(R.string.layout_spare)).assertExists()
        select()
        tap(R.string.layout_pick_all)
        rule.onNodeWithText("A5").performClick()
        rule.onNodeWithText(number(R.plurals.layout_picked, 4)).assertExists()
        shot("spare-picked")
        tap(R.string.layout_delete)
        rule.onNodeWithText(number(R.plurals.layout_delete_title, 4)).assertExists()
        rule.onNodeWithText(number(R.plurals.delete_key_more, 1)).assertExists()
        shot("spare-delete")
        rule.onAllNodesWithText(text(R.string.layout_delete)).onLast().performClick()
        rule.waitForIdle()
        assertEquals(listOf("A5"), names(settings.layouts.value.spare))
        rule.onNodeWithText(number(R.plurals.layout_deleted, 4)).assertIsDisplayed()
        shot("spare-deleted")
        select()
        tap(R.string.layout_pick_all)
        tap(R.string.layout_delete)
        rule.onAllNodesWithText(text(R.string.layout_delete)).onLast().performClick()
        rule.waitForIdle()
        rule.onNodeWithText(text(R.string.layout_none_title)).assertIsDisplayed()
        rule.onNodeWithContentDescription(text(R.string.layout_pick)).assertIsNotEnabled()
        shot("spare-empty")
    }

    @Test
    fun whatIsSelectedStaysWhenTheActivityIsMadeAgain() {
        fullSetup(listOf("A1", "A2"))
        val again = StateRestorationTester(rule)
        again.setContent { TastyTheme(darkTheme = true) { SettingsScreen(onClose = {}) } }
        openSpares()
        rule.onNodeWithContentDescription(text(R.string.layout_pick)).performClick()
        rule.onNodeWithText("A2").performClick()
        rule.waitForIdle()
        again.emulateSavedInstanceStateRestore()
        rule.onNodeWithText(number(R.plurals.layout_picked, 1)).assertExists()
        rule.onNodeWithText("A2").assertIsOn()
        rule.onNodeWithText("A1").assertIsOff()
    }

    @Test
    fun aHundredSpareLayoutsAreWarnedAboutUntilOneIsDeleted() {
        fullSetup(List(100) { "Extra $it" })
        val mark = context.getString(R.string.layout_many_mark, 100)
        val warning = context.getString(R.string.layout_many_title, 100)
        open()
        rule.onNodeWithText(mark).assertIsDisplayed()
        shot("settings-many")
        tap(R.string.size_title)
        rule.onNodeWithText(warning).assertIsDisplayed()
        shot("layouts-many")
        scrollTo(R.string.layout_spare)
        tap(R.string.layout_spare)
        rule.onNodeWithText("Extra 0").performClick()
        rule.waitForIdle()
        scrollTo(R.string.layout_delete)
        tap(R.string.layout_delete)
        rule.onAllNodesWithText(text(R.string.layout_delete)).onLast().performClick()
        rule.waitForIdle()
        back()
        rule.onNodeWithText(context.getString(R.string.layout_many_title, 99)).assertDoesNotExist()
        rule.onNodeWithText(text(R.string.layout_many_body)).assertDoesNotExist()
        back()
        rule.onNodeWithText(context.getString(R.string.layout_many_mark, 99)).assertDoesNotExist()
        rule.onNodeWithText(text(R.string.size_title)).assertIsDisplayed()
    }

    @Test
    fun theActionsOfTheBaysAreListed() {
        val buttons = listOf(AppAction.ToggleLeftBay, AppAction.ToggleFloatingKeys).map { QuickEntry.Run(it) }
        settings.updateEasy { it.copy(buttons = buttons) }
        open()
        tap(R.string.settings_accessibility)
        tap(R.string.a11y_buttons)
        tap(R.string.bay_toggle_left)
        // Only the floating keys belong to the layout: a bay is put away at one size.
        rule.onNodeWithText(text(R.string.size_action_detail)).assertDoesNotExist()
        shot("button-bay-action")
        back()
        tap(R.string.pad_toggle)
        rule.onNodeWithText(text(R.string.size_action_detail)).assertExists()
        shot("button-pad-action")
        back()
        back()
        tap(R.string.size_where)
        rule.onNodeWithText(text(R.string.size_note)).assertExists()
        back()
        back()
        tap(R.string.settings_keys)
        tap(R.string.size_bars_heading)
        rule.onNodeWithText(text(R.string.bay_toggle_bottom)).assertExists()
        shot("settings-keys-bays")
    }

    private fun cell(
        row: Int,
        col: Int,
        holds: String,
    ) = rule.onNodeWithContentDescription("${context.getString(R.string.pad_cell_title, row, col)}, $holds")

    @Test
    fun aFloatingKeyIsPickedByTouchMovedAndCleared() {
        open()
        tap(R.string.settings_accessibility)
        tap(R.string.pad_layout)
        shot("pad-page")
        tap(R.string.pad_columns)
        rule.onNodeWithText("4").performClick()
        rule.waitForIdle()
        cell(1, 4, text(R.string.pad_cell_empty)).performClick()
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Ctrl").performClick()
        rule.waitForIdle()
        // Ctrl alone is no key.
        assertNull(settings.pad.value.at(0, 3))
        rule.onNodeWithContentDescription("Esc").performClick()
        rule.waitForIdle()
        assertEquals(
            KeyChord(ctrl = true, key = "escape"),
            settings.pad.value
                .at(0, 3)
                ?.chord,
        )
        shot("pad-key")
        back()
        cell(1, 4, "Ctrl+Esc").performClick()
        rule.waitForIdle()
        shot("pad-cell")
        tap(R.string.pad_move)
        tap(R.string.qa_move_down)
        assertNull(settings.pad.value.at(0, 3))
        rule.onNodeWithText(context.getString(R.string.pad_cell_title, 2, 4)).assertExists()
        tap(R.string.qa_icon)
        shot("pad-icon")
        rule.onNodeWithContentDescription(text(R.string.qa_icon_star)).performClick()
        rule.waitForIdle()
        assertEquals(
            IconRef.Tasty("star"),
            settings.pad.value
                .at(1, 3)
                ?.icon,
        )
        back()
        back()
        shot("pad-page-edited")
        tap(R.string.pad_columns)
        rule.onNodeWithText("3").performClick()
        rule.waitForIdle()
        shot("pad-shrink")
        tap(R.string.pad_shrink_ok)
        assertEquals(FloatingKeys.FIRST, settings.pad.value)
    }

    @Test
    fun keybindingPages() {
        open()
        tap(R.string.settings_keys)
        shot("settings-keys")
        tap(R.string.keybind_group_tab)
        shot("settings-keys-tab")
        tap(R.string.tab_new)
        shot("settings-keys-action")
        back()
        back()
        back()
        rule.onNodeWithText(text(R.string.settings_transfer)).performClick()
        rule.waitForIdle()
        shot("settings-transfer")
    }

    private companion object {
        val TALL = ScreenSize(360, 5000)
        val WIDE = ScreenSize(5000, 360)
    }
}
