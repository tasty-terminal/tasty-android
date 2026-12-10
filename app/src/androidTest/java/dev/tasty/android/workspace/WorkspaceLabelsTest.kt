package dev.tasty.android.workspace

import android.system.Os
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.MainActivity
import dev.tasty.android.core.SplitOrientation
import dev.tasty.android.ui.InputPopup
import dev.tasty.android.ui.ScreenShots.shot
import dev.tasty.android.ui.theme.TastyTheme
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The workspace texts a screenshot of the plain screen does not show, in the app's language: the
 * click labels of the bar buttons, the hint of the emptied tab name field and the notice of a
 * shell that did not start in a split pane.
 */
@RunWith(AndroidJUnit4::class)
class WorkspaceLabelsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun nodes(root: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> =
        sequence {
            yield(root)
            for (i in 0 until root.childCount) root.getChild(i)?.let { yieldAll(nodes(it)) }
        }

    /** The first node of the app's window that [pick] takes, looked for until it is there. */
    private fun onScreen(
        what: String,
        pick: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo {
        val end = System.nanoTime() + WAIT_NANOS
        while (true) {
            instrumentation.waitForIdleSync()
            val found = instrumentation.uiAutomation.rootInActiveWindow?.let { root -> nodes(root).firstOrNull(pick) }
            if (found != null) return found
            check(System.nanoTime() < end) { "no $what on screen" }
            Thread.sleep(STEP_MS)
        }
    }

    private fun clickLabel(node: AccessibilityNodeInfo): String? =
        node.actionList
            .firstOrNull { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            ?.label
            ?.toString()

    private fun text(
        scenario: ActivityScenario<MainActivity>,
        id: Int,
    ): String {
        var text = ""
        scenario.onActivity { text = it.getString(id) }
        return text
    }

    @Test
    fun theBarButtonsSayWhatATapDoes() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for ((name, id) in listOf("tab_new" to R.string.tab_new, "menu_open" to R.string.menu_open)) {
                val label = text(scenario, id)
                val button = onScreen("button $label") { clickLabel(it) == label }
                Log.i(TAG, "click label $name=${clickLabel(button)}")
                assertTrue(button.isClickable)
            }
        }
    }

    @Test
    fun theEmptiedTabNameFieldShowsItsHint() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                it.setContent {
                    TastyTheme(darkTheme = true) {
                        WorkspaceScreen {
                            InputPopup(
                                title = stringResource(R.string.tab_rename),
                                initial = "",
                                placeholder = stringResource(R.string.tab_name),
                                confirmLabel = stringResource(R.string.rename),
                                cancelLabel = stringResource(R.string.cancel),
                                onConfirm = {},
                                onDismiss = {},
                            )
                        }
                    }
                }
            }
            shot("tab-rename-empty")
        }
    }

    /**
     * The shell does not start while the app's files folder, its home, cannot be entered. The
     * pane is split in two and its surface in two again, so the notice is drawn in three views.
     */
    @Test
    fun aShellThatDidNotStartSaysSoInEachSplitView() {
        val home = instrumentation.targetContext.filesDir.path
        val mode = Os.stat(home).st_mode and MODE_BITS
        Os.chmod(home, 0)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                shot("start-failed")
                var surfaces = 0
                scenario.onActivity { activity ->
                    val model = ViewModelProvider(activity)[WorkspaceViewModel::class.java]
                    val first = checkNotNull(model.snapshot.value.focusedPane())
                    model.splitPane(first.id.toLong(), SplitOrientation.SIDE_BY_SIDE)
                    val pane = checkNotNull(model.snapshot.value.focusedPane())
                    val tab = pane.tabs.first { it.id == pane.activeTab }
                    model.splitSurface(tab.focusedSurface.toLong(), SplitOrientation.SIDE_BY_SIDE)
                    surfaces = model.snapshot.value.surfaces.size
                }
                assertEquals(3, surfaces)
                shot("start-failed-split")
            }
        } finally {
            Os.chmod(home, mode)
            Log.i(TAG, "home mode restored ${Integer.toOctalString(Os.stat(home).st_mode and MODE_BITS)}")
        }
    }

    private companion object {
        const val TAG = "WorkspaceLabels"
        const val WAIT_NANOS = 10_000_000_000L
        const val STEP_MS = 100L

        // The permission bits of a file mode (octal 7777).
        const val MODE_BITS = 0xFFF
    }
}
