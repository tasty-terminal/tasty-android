package dev.tasty.android.workspace

import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.MainActivity
import dev.tasty.android.seeWindows
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.Layouts
import dev.tasty.android.ui.ScreenShots.shot
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Easy controls bar on a device: the first setup's button opens its menu, a row that opens a
 * menu shows it in the same popup, Cancel only closes, and a row that runs an action runs it.
 */
@RunWith(AndroidJUnit4::class)
class QuickBarTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val settings = AppSettings.of(context)

    @Before
    @After
    fun firstSetup() {
        instrumentation.uiAutomation.seeWindows()
        settings.replaceControls(EasyControls.FIRST, FloatingKeys.FIRST, emptyMap())
        settings.updateLayouts { Layouts() }
    }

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
            check(System.nanoTime() < end) { "not so in time: $what" }
            Thread.sleep(STEP_MS)
        }
    }

    private fun clickLabel(node: AccessibilityNodeInfo): String? =
        node.actionList
            .firstOrNull { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            ?.label
            ?.toString()

    private fun shown(text: String) = find { it.text?.toString() == text } != null

    private fun tapText(text: String) {
        waitUntil("$text is there") { shown(text) }
        val node = checkNotNull(find { it.text?.toString() == text })
        val target = generateSequence(node) { it.parent }.first { it.isClickable }
        assertTrue(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun openButton(label: String) {
        waitUntil("the button is there") { find { clickLabel(it) == label } != null }
        assertTrue(checkNotNull(find { clickLabel(it) == label }).performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun ActivityScenario<MainActivity>.surfaces(): Int {
        var count = 0
        onActivity {
            count =
                ViewModelProvider(it)[WorkspaceViewModel::class.java]
                    .snapshot.value.surfaces.size
        }
        return count
    }

    @Test
    fun theFirstSetupsMenuOpensItsMenusInPlaceAndRunsItsActions() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val button = context.getString(R.string.qa_menu_default, 1)
            val pane = context.getString(R.string.keybind_group_pane)
            val split = context.getString(R.string.pane_split_right)
            val closePane = context.getString(R.string.pane_close)
            val note = context.getString(R.string.qa_confirm_close)
            openButton(button)
            waitUntil("the menu opens") { shown(pane) }
            shot("quick-menu")
            tapText(pane)
            waitUntil("the pane menu opens in place") { shown(split) }
            shot("quick-menu-pane")
            tapText(closePane)
            waitUntil("the confirmation opens with its description") { shown(note) }
            shot("quick-menu-confirm")
            tapText(context.getString(R.string.qa_cancel))
            waitUntil("cancel closes the popup") { !shown(note) }
            val before = scenario.surfaces()
            openButton(button)
            tapText(pane)
            tapText(split)
            waitUntil("the pane is split") { scenario.surfaces() == before + 1 }
            waitUntil("running an action closes the popup") { !shown(split) }
        }
    }

    private companion object {
        const val WAIT_NANOS = 10_000_000_000L
        const val STEP_MS = 100L
    }
}
