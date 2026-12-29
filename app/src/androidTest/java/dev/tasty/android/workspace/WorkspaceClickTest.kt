package dev.tasty.android.workspace

import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.rightClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.Layouts
import dev.tasty.android.ui.windowSize
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class WorkspaceClickTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var model: WorkspaceViewModel

    @Before
    fun open() {
        model = rule.runOnUiThread { ViewModelProvider(rule.activity)[WorkspaceViewModel::class.java] }
        val settings = AppSettings.of(rule.activity)
        settings.updateLayouts { Layouts() }
        rule.setContent {
            val size = windowSize()
            LaunchedEffect(size) {
                settings.updateLayouts {
                    Layouts().rested(size, "Test").changedAt(size) {
                        LayoutSetup.defaultFor(landscape = true, screen = size.width).with(easy = false, pad = false)
                    }
                }
            }
            WorkspaceScreen(model = model)
        }
    }

    @After
    fun reset() = AppSettings.of(rule.activity).updateLayouts { Layouts() }

    @Test
    fun rightClickOnAnInactiveWorkspaceOpensItsMenuWithoutSwitching() {
        val other =
            rule.runOnIdle {
                val name =
                    model.snapshot.value.workspaces
                        .single()
                        .name
                model.newWorkspace()
                name
            }
        val active = model.snapshot.value.activeWorkspace
        rule.onNodeWithContentDescription(other).performMouseInput { rightClick() }
        rule.onNodeWithText(rule.activity.getString(R.string.bay_rename_workspace)).assertIsDisplayed()
        assertEquals(active, model.snapshot.value.activeWorkspace)
    }

    @Test
    fun rightClickOnAnInactiveTabOpensItsMenuWithoutSwitching() {
        rule.runOnIdle {
            val pane = checkNotNull(model.snapshot.value.focusedPane())
            model.renameTab(pane.activeTab.toLong(), "Build")
            model.newTab(pane.id.toLong())
        }
        val active = checkNotNull(model.snapshot.value.focusedPane()).activeTab
        rule.onNodeWithText("Build").performMouseInput { rightClick() }
        rule.onNodeWithText(rule.activity.getString(R.string.tab_rename)).assertIsDisplayed()
        assertEquals(active, checkNotNull(model.snapshot.value.focusedPane()).activeTab)
    }
}
