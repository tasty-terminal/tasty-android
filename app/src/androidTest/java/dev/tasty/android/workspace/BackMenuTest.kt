package dev.tasty.android.workspace

import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.MainActivity
import dev.tasty.android.seeWindows
import dev.tasty.android.ui.ScreenShots.shot
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Going back over the workspace: the menu first, then out of the app; anything open is cancelled. */
@RunWith(AndroidJUnit4::class)
class BackMenuTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Before
    fun seeTheScreen() = instrumentation.uiAutomation.seeWindows()

    private fun nodes(root: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> =
        sequence {
            yield(root)
            for (i in 0 until root.childCount) root.getChild(i)?.let { yieldAll(nodes(it)) }
        }

    private fun find(pick: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        instrumentation.waitForIdleSync()
        return instrumentation.uiAutomation.rootInActiveWindow?.let { root -> nodes(root).firstOrNull(pick) }
    }

    private fun waitUntil(
        what: String,
        holds: () -> Boolean,
    ) {
        val end = System.nanoTime() + WAIT_NANOS
        while (!holds()) {
            if (System.nanoTime() >= end) {
                shot("back-menu-late")
                error("not so in time: $what")
            }
            Thread.sleep(STEP_MS)
        }
    }

    private fun clickLabel(node: AccessibilityNodeInfo): String? =
        node.actionList
            .firstOrNull { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            ?.label
            ?.toString()

    private fun ActivityScenario<MainActivity>.text(id: Int): String {
        var text = ""
        onActivity { text = it.getString(id) }
        return text
    }

    private fun ActivityScenario<MainActivity>.back() = onActivity { it.onBackPressedDispatcher.onBackPressed() }

    private fun ActivityScenario<MainActivity>.finishing(): Boolean {
        var finishing = false
        onActivity { finishing = it.isFinishing }
        return finishing
    }

    @Test
    fun backOpensTheMenuAndBackAgainLeavesTheApp() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val heading = scenario.text(R.string.menu_workspaces)
            assertFalse(find { it.text?.toString() == heading } != null)
            scenario.back()
            waitUntil("the menu opens") { find { it.text?.toString() == heading } != null }
            assertFalse(scenario.finishing())
            val hint = scenario.text(R.string.menu_exit_hint)
            assertTrue(find { it.text?.toString() == hint } != null)
            shot("back-menu")
            scenario.back()
            waitUntil("the activity ends") { scenario.state == Lifecycle.State.DESTROYED }
        }
    }

    @Test
    fun theLogosMenuOnlyCloses() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val heading = scenario.text(R.string.menu_workspaces)
            val open = scenario.text(R.string.menu_open)
            waitUntil("the logo is there") { find { clickLabel(it) == open } != null }
            assertTrue(checkNotNull(find { clickLabel(it) == open }).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            waitUntil("the menu opens") { find { it.text?.toString() == heading } != null }
            val hint = scenario.text(R.string.menu_exit_hint)
            assertEquals(null, find { it.text?.toString() == hint })
            scenario.back()
            waitUntil("the menu closes") { find { it.text?.toString() == heading } == null }
            assertFalse(scenario.finishing())
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
    }

    @Test
    fun backFromAPageShowsTheWorkspaceAndKeepsItsSurfaces() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val heading = scenario.text(R.string.menu_workspaces)
            val settings = scenario.text(R.string.menu_settings)
            val general = scenario.text(R.string.settings_general)
            val before = scenario.surfaces()
            scenario.back()
            waitUntil("the menu opens") { find { it.text?.toString() == heading } != null }
            // The row may be out of view in a short window: scroll the list until it is there.
            waitUntil("the settings row is there") {
                val there = find { it.text?.toString() == settings } != null
                if (!there) find { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                there
            }
            val row = checkNotNull(find { it.text?.toString() == settings })
            assertTrue((if (row.isClickable) row else row.parent).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            waitUntil("the settings open") { find { it.text?.toString() == general } != null }
            scenario.back()
            waitUntil("the settings close") { find { it.text?.toString() == general } == null }
            assertFalse(scenario.finishing())
            assertEquals(null, find { it.text?.toString() == heading })
            assertEquals(before, scenario.surfaces())
        }
    }

    private fun ActivityScenario<MainActivity>.surfaces(): List<ULong> {
        var surfaces = emptyList<ULong>()
        onActivity { surfaces = ViewModelProvider(it)[WorkspaceViewModel::class.java].snapshot.value.surfaces }
        return surfaces
    }

    private companion object {
        const val WAIT_NANOS = 10_000_000_000L
        const val STEP_MS = 100L
    }
}
