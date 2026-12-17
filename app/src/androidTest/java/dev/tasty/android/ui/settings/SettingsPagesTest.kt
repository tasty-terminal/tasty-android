package dev.tasty.android.ui.settings

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.ui.ScreenShots.shot
import dev.tasty.android.ui.SettingsScreen
import dev.tasty.android.ui.theme.TastyTheme
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Walks the Settings pages on a device: every page goes back by its own back button, the
 * Easy controls switch is kept, and each page is saved as a screenshot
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
        settings.replaceEasy(EasyControls.FIRST, emptyMap())
        settings.keyDraft.value = null
    }

    @After
    fun putBack() {
        settings.replaceEasy(EasyControls.FIRST, emptyMap())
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
    fun theEasyControlsSwitchIsKept() {
        open()
        tap(R.string.settings_accessibility)
        tap(R.string.a11y_easy)
        assertEquals(false, settings.easy.value.on)
        tap(R.string.a11y_easy)
        assertEquals(true, settings.easy.value.on)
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
