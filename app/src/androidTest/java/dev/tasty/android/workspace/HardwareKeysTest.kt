package dev.tasty.android.workspace

import android.os.SystemClock
import android.view.KeyEvent
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.MainActivity
import dev.tasty.android.terminal.SurfaceSession
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A hardware keyboard types into the terminal in use without a touch on it first: right after the
 * app starts, and in a tab that has just opened.
 */
@RunWith(AndroidJUnit4::class)
class HardwareKeysTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun waitUntil(
        what: String,
        holds: () -> Boolean,
    ) {
        val end = SystemClock.uptimeMillis() + WAIT_MS
        while (!holds()) {
            check(SystemClock.uptimeMillis() < end) { "not so in time: $what" }
            SystemClock.sleep(STEP_MS)
        }
    }

    private fun <T> ActivityScenario<MainActivity>.onTerminal(read: (SurfaceSession) -> T): T {
        var value: T? = null
        onActivity {
            val model = ViewModelProvider(it)[WorkspaceViewModel::class.java]
            val pane = checkNotNull(model.snapshot.value.focusedPane())
            val tab = pane.tabs.first { tab -> tab.id == pane.activeTab }
            value = read(model.session(tab.focusedSurface.toLong()))
        }
        return checkNotNull(value)
    }

    private fun ActivityScenario<MainActivity>.screen(): String =
        onTerminal { terminal ->
            val lines =
                terminal.session
                    ?.snapshot()
                    ?.lines
                    .orEmpty()
            lines.joinToString("\n") { spans -> spans.joinToString("") { it.text } }
        }

    /** Starts a program that shows each key it gets, such as `^[[C`. */
    private fun ActivityScenario<MainActivity>.showKeys() {
        waitUntil("the shell is ready") { screen().contains('$') }
        onTerminal { checkNotNull(it.session).write("clear; echo ready; cat -v\n".toByteArray()) }
        waitUntil("cat runs") { screen().lines().any { it.trim() == "ready" } }
        instrumentation.waitForIdleSync()
    }

    // An arrow key, because one that finds no view in focus only moves the focus.
    @Test
    fun theFirstKeyAfterTheStartIsTyped() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.showKeys()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            waitUntil("Right is typed") { scenario.screen().contains("^[[C") }
        }
    }

    @Test
    fun theFirstKeyInANewTabIsTyped() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.showKeys()
            scenario.onActivity { activity ->
                val model = ViewModelProvider(activity)[WorkspaceViewModel::class.java]
                model.newTab(checkNotNull(model.snapshot.value.focusedPane()).id.toLong())
            }
            scenario.showKeys()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            waitUntil("Right is typed") { scenario.screen().contains("^[[C") }
        }
    }

    /** The terminal has the focus from the start, and only a touch on it asks for the on-screen keyboard. */
    @Test
    fun theStartLeavesTheOnScreenKeyboardAway() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.showKeys()
            val end = SystemClock.uptimeMillis() + KEYBOARD_MS
            while (SystemClock.uptimeMillis() < end) {
                scenario.onActivity { activity ->
                    val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
                    assertFalse(checkNotNull(insets).isVisible(WindowInsetsCompat.Type.ime()))
                }
                SystemClock.sleep(STEP_MS)
            }
        }
    }

    private companion object {
        const val WAIT_MS = 15_000L
        const val STEP_MS = 50L
        const val KEYBOARD_MS = 2_000L
    }
}
