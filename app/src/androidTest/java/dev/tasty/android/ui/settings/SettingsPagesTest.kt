package dev.tasty.android.ui.settings

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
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
import dev.tasty.android.settings.QuickEntry
import dev.tasty.android.settings.ScreenSize
import dev.tasty.android.settings.ScreenSizes
import dev.tasty.android.settings.SizeSetup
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

/**
 * Walks the Settings pages on a device: every page goes back by its own back button, the
 * settings of a screen size are kept, and each page is saved as a screenshot
 * ([dev.tasty.android.ui.ScreenShots]) for the review of the screens.
 */
@RunWith(AndroidJUnit4::class)
class SettingsPagesTest {
    @get:Rule
    val rule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val settings = AppSettings.of(context)
    private var closed = false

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
        settings.updateSizes { ScreenSizes() }
        settings.keyDraft.value = null
    }

    @After
    fun putBack() {
        settings.replaceControls(EasyControls.FIRST, FloatingKeys.FIRST, emptyMap())
        settings.updateSizes { ScreenSizes() }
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

    @Test
    fun aScreenSizeAndItsBaysAreSetAndKept() {
        // One size this window cannot have, so every step works on a size that is not on screen.
        val size = ScreenSize(360, 5000)
        settings.updateSizes { it.rested(size).setUp(ScreenSize(5000, 360)).shared(ScreenSize(400, 420), size) }
        val setup = { settings.sizes.value.setup(size) }
        open()
        tap(R.string.size_title)
        shot("sizes")
        rule.onNodeWithText(context.resources.getQuantityString(R.plurals.size_also, 1, 1, size.numbers)).performClick()
        rule.waitForIdle()
        shot("size")
        tap(R.string.bay_left)
        rule.onNodeWithText(text(R.string.bay_add)).assertIsNotEnabled()
        tap(R.string.bay_use)
        assertEquals(BayWidth.Narrow, setup().bay(Edge.Left).width)
        for (widget in listOf(R.string.bay_logo, R.string.bay_workspaces)) {
            tap(R.string.bay_add)
            tap(widget)
        }
        assertEquals(listOf(BayWidget.Logo, BayWidget.Workspaces), setup().bay(Edge.Left).widgets)
        shot("size-bay")
        tap(R.string.bay_width)
        rule.onNodeWithText(text(R.string.bay_wide)).assertIsNotEnabled()
        shot("size-bay-width")
        tap(R.string.bay_medium)
        assertEquals(BayWidth.Medium, setup().bay(Edge.Left).width)
        back()
        tap(R.string.bay_top)
        tap(R.string.bay_use)
        tap(R.string.bay_add)
        rule.onNodeWithText(text(R.string.bay_workspaces)).assertIsNotEnabled()
        shot("size-bay-add")
        // Picked here, the logo leaves the sidebar.
        tap(R.string.bay_logo)
        assertEquals(listOf(BayWidget.Workspaces), setup().bay(Edge.Left).widgets)
        assertEquals(Edge.Top, setup().bayOf(BayWidget.Logo))
        back()
        shot("size-edited")
        tap(R.string.a11y_easy)
        assertFalse(setup().easy)
        val other = ScreenSize(5000, 360)
        assertTrue(
            settings.sizes.value
                .setup(other)
                .easy,
        )
    }

    @Test
    fun aScreenSizeGoesBackToTheDefaultLayout() {
        val size = ScreenSize(360, 5000)
        settings.updateSizes { it.rested(size).shared(ScreenSize(400, 420), size) }
        val setup = { settings.sizes.value.setup(size) }
        val scrollTo = { id: Int -> rule.onNode(hasScrollAction()).performScrollToNode(hasText(text(id))) }
        open()
        tap(R.string.size_title)
        rule.onNodeWithText(context.resources.getQuantityString(R.plurals.size_also, 1, 1, size.numbers)).performClick()
        rule.waitForIdle()
        scrollTo(R.string.size_reset)
        rule.onNodeWithText(text(R.string.size_reset)).assertIsNotEnabled()
        scrollTo(R.string.size_list)
        tap(R.string.size_list)
        assertFalse(setup().list)
        scrollTo(R.string.size_reset)
        shot("size-reset-row")
        tap(R.string.size_reset)
        shot("size-reset")
        tap(R.string.pad_reset_ok)
        assertEquals(SizeSetup.defaultFor(size), setup())
        assertTrue(setup().list)
    }

    @Test
    fun theActionsOfTheBaysAreListed() {
        settings.updateEasy { it.copy(buttons = listOf(QuickEntry.Run(AppAction.ToggleLeftBay))) }
        open()
        tap(R.string.settings_accessibility)
        tap(R.string.a11y_buttons)
        tap(R.string.bay_toggle_left)
        rule.onNodeWithText(text(R.string.size_action_detail)).assertExists()
        shot("button-bay-action")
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
}
