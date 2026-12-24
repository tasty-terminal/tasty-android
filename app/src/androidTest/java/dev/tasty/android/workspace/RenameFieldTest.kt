package dev.tasty.android.workspace

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.MainActivity
import dev.tasty.android.seeWindows
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.Layouts
import dev.tasty.android.ui.ScreenShots.shot
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The field of the rename popup keeps the keys while the on-screen keyboard resizes the terminal behind it. */
@RunWith(AndroidJUnit4::class)
class RenameFieldTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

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
        val end = SystemClock.uptimeMillis() + WAIT_MS
        while (!holds()) {
            if (SystemClock.uptimeMillis() >= end) {
                shot("rename-late")
                error("not so in time: $what")
            }
            SystemClock.sleep(STEP_MS)
        }
    }

    private fun act(
        name: String,
        action: Int,
    ) {
        waitUntil("$name is there") { find { it.text?.toString() == name } != null }
        var node = find { it.text?.toString() == name }
        while (node != null && node.actionList.none { it.id == action }) node = node.parent
        assertTrue(checkNotNull(node).performAction(action))
    }

    private fun ActivityScenario<MainActivity>.tabName(): String {
        var name = ""
        onActivity {
            val pane = ViewModelProvider(it)[WorkspaceViewModel::class.java].snapshot.value.focusedPane()
            name = checkNotNull(pane).tabs.single().let { tab -> tab.customTitle ?: tab.title }
        }
        return name
    }

    private fun ActivityScenario<MainActivity>.keyboardUp(): Boolean {
        var up = false
        onActivity {
            val insets = ViewCompat.getRootWindowInsets(it.window.decorView)
            up = insets?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        return up
    }

    @Test
    fun theNameIsTypedWhileTheKeyboardComesIn() {
        instrumentation.uiAutomation.seeWindows()
        val shell = instrumentation.uiAutomation.executeShellCommand(SHOW_KEYBOARD)
        ParcelFileDescriptor.AutoCloseInputStream(shell).use { it.readBytes() }
        // A size kept from another test would have the app ask about this one.
        AppSettings.of(instrumentation.targetContext).updateLayouts { Layouts() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val rename = instrumentation.targetContext.getString(R.string.tab_rename)
            act(scenario.tabName(), AccessibilityNodeInfo.ACTION_LONG_CLICK)
            act(rename, AccessibilityNodeInfo.ACTION_CLICK)
            waitUntil("the field has the keys") { find { it.isEditable && it.isFocused } != null }
            waitUntil("the keyboard is up") { scenario.keyboardUp() }
            SystemClock.sleep(SETTLE_MS)
            instrumentation.sendStringSync("build")
            waitUntil("the name is typed") { find { it.isEditable && it.text?.toString() == "build" } != null }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
            waitUntil("the tab is renamed") { scenario.tabName() == "build" }
        }
    }

    private companion object {
        const val SHOW_KEYBOARD = "settings put secure show_ime_with_hard_keyboard 1"
        const val WAIT_MS = 10_000L
        const val STEP_MS = 100L

        /** Longer than the keyboard takes to slide in. */
        const val SETTLE_MS = 1_000L
    }
}
