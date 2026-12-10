package dev.tasty.android.terminal

import android.content.res.Resources
import android.os.SystemClock
import android.system.Os
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.MainActivity
import dev.tasty.android.core.SplitOrientation
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.LanguageDevice
import dev.tasty.android.ui.ScreenShots.shot
import dev.tasty.android.workspace.WorkspaceViewModel
import dev.tasty.android.workspace.focusedPane
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Screenshots of the terminal notice ([ScreenShots][dev.tasty.android.ui.ScreenShots]) in each
 * language of the app, for the review against the design. The display is made 320 dp wide; each
 * notice is shot at its whole width and in a surface split in two: a shell that exited, and one
 * that could not start with the system's reason and with a long reason.
 */
@RunWith(AndroidJUnit4::class)
class TerminalNoticeShotsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val home = instrumentation.targetContext.filesDir.path
    private val homeMode = Os.stat(home).st_mode and MODE_BITS

    private fun shell(command: String) {
        instrumentation.uiAutomation.executeShellCommand(command).close()
        SystemClock.sleep(SHELL_SETTLE_MS)
    }

    @Before
    fun narrow() {
        val width = Resources.getSystem().displayMetrics.widthPixels
        shell("wm density ${width * DENSITY_DEFAULT / PHONE_DP}")
    }

    @After
    fun putBack() {
        Os.chmod(home, homeMode)
        shell("wm density reset")
        LanguageDevice.reset()
    }

    /** The app on screen in [language], with one surface. */
    private fun start(language: AppLanguage.Listed): MainActivity {
        LanguageDevice.launch()
        LanguageDevice.choose(language)
        LanguageDevice.awaitScreen(language.tag)
        return LanguageDevice.activity()
    }

    private fun model(activity: MainActivity): WorkspaceViewModel =
        ViewModelProvider(activity)[WorkspaceViewModel::class.java]

    private fun sessions(activity: MainActivity): List<SurfaceSession> {
        lateinit var found: List<SurfaceSession>
        instrumentation.runOnMainSync {
            val model = model(activity)
            found =
                model.snapshot.value.surfaces
                    .map { model.session(it.toLong()) }
        }
        return found
    }

    private fun terminalViews(view: View): List<TerminalView> =
        when (view) {
            is TerminalView -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { terminalViews(view.getChildAt(it)) }
            else -> emptyList()
        }

    private fun redraw(activity: MainActivity) {
        instrumentation.runOnMainSync { terminalViews(activity.window.decorView).forEach(View::invalidate) }
        instrumentation.waitForIdleSync()
    }

    /** Splits the focused surface side by side, so each half is half of the 320 dp display. */
    private fun split(activity: MainActivity) {
        instrumentation.runOnMainSync {
            val model = model(activity)
            val pane = checkNotNull(model.snapshot.value.focusedPane())
            val tab = pane.tabs.first { it.id == pane.activeTab }
            model.splitSurface(tab.focusedSurface.toLong(), SplitOrientation.SIDE_BY_SIDE)
        }
        LanguageDevice.settle()
        assertEquals(2, sessions(activity).size)
    }

    /** Ends every shell with `exit` and waits until each view shows it. */
    private fun exitAll(activity: MainActivity) {
        val all = sessions(activity)
        val end = SystemClock.uptimeMillis() + WAIT_MS
        while (all.any { it.session == null }) {
            check(SystemClock.uptimeMillis() < end) { "a shell did not start" }
            SystemClock.sleep(STEP_MS)
        }
        all.forEach { checkNotNull(it.session).write("exit\n".toByteArray()) }
        while (!all.all { it.status.exited }) {
            check(SystemClock.uptimeMillis() < end) { "a shell did not exit" }
            redraw(activity)
            SystemClock.sleep(STEP_MS)
        }
        redraw(activity)
    }

    private fun failAll(
        activity: MainActivity,
        reason: String,
    ) {
        sessions(activity).forEach { NoticeViews.putStatus(it, TerminalStatus(error = reason)) }
        redraw(activity)
    }

    @Test
    fun noticesInEachLanguage() {
        for (language in AppLanguage.Listed.entries) {
            val name = { scene: String -> shot("terminal-notice-${language.tag}-$scene") }

            var activity = start(language)
            exitAll(activity)
            name("full-exited")
            failAll(activity, LONG_REASON)
            name("full-failed-long")

            activity = start(language)
            split(activity)
            exitAll(activity)
            name("split-exited")
            failAll(activity, LONG_REASON)
            name("split-failed-long")

            // The shell cannot start while its home, the app's files folder, cannot be entered.
            Os.chmod(home, 0)
            try {
                activity = start(language)
                name("full-failed")
                split(activity)
                name("split-failed")
            } finally {
                Os.chmod(home, homeMode)
            }
        }
    }

    private companion object {
        const val PHONE_DP = 320
        const val DENSITY_DEFAULT = 160
        const val SHELL_SETTLE_MS = 1_500L
        const val WAIT_MS = 10_000L
        const val STEP_MS = 50L

        // The permission bits of a file mode (octal 7777).
        const val MODE_BITS = 0xFFF

        // A path and an OS error, longer than the notice holds at any width.
        const val LONG_REASON =
            "spawn /data/user/0/io.github.tasty_terminal.tasty/files/usr/bin/login: No such file or directory (os error 2)"
    }
}
