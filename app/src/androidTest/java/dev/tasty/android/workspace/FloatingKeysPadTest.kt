package dev.tasty.android.workspace

import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.MainActivity
import dev.tasty.android.seeWindows
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.PadAxis
import dev.tasty.android.settings.PadKey
import dev.tasty.android.settings.PadPlace
import dev.tasty.android.ui.ScreenShots.shot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The floating keys on a device, with touches as a finger makes them: a tap types the key once, a
 * finger that moves moves the pad and types nothing, and a key held long shows its name and types
 * nothing.
 */
@RunWith(AndroidJUnit4::class)
class FloatingKeysPadTest {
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

    /** Where the pad is in the one layout there is. */
    private fun place(): PadPlace =
        settings.layouts.value.active
            .singleOrNull()
            ?.setup
            ?.place ?: PadPlace.FIRST

    private fun nodes(root: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> =
        sequence {
            yield(root)
            for (i in 0 until root.childCount) root.getChild(i)?.let { yieldAll(nodes(it)) }
        }

    private fun bounds(key: String): Rect? {
        instrumentation.waitForIdleSync()
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        val node = nodes(root).firstOrNull { it.contentDescription?.toString() == key } ?: return null
        // The node may be a copy from before the pad moved.
        return if (node.refresh()) Rect().also(node::getBoundsInScreen) else null
    }

    private fun shown(text: String): Boolean =
        instrumentation.uiAutomation.rootInActiveWindow?.let { root ->
            nodes(root).any { it.text?.toString() == text }
        } == true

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

    private fun touch(
        action: Int,
        down: Long,
        x: Float,
        y: Float,
    ) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
        event.recycle()
    }

    private fun middle(key: String): Pair<Float, Float> {
        waitUntil("$key is there") { bounds(key) != null }
        return checkNotNull(bounds(key)).let { it.exactCenterX() to it.exactCenterY() }
    }

    private fun tap(key: String) {
        val (x, y) = middle(key)
        val down = SystemClock.uptimeMillis()
        touch(MotionEvent.ACTION_DOWN, down, x, y)
        touch(MotionEvent.ACTION_UP, down, x, y)
    }

    private fun drag(
        key: String,
        dx: Float,
        dy: Float,
    ) {
        val (x, y) = middle(key)
        val down = SystemClock.uptimeMillis()
        touch(MotionEvent.ACTION_DOWN, down, x, y)
        for (step in 1..STEPS) {
            touch(MotionEvent.ACTION_MOVE, down, x + dx * step / STEPS, y + dy * step / STEPS)
            SystemClock.sleep(FRAME_MS)
        }
        touch(MotionEvent.ACTION_UP, down, x + dx, y + dy)
        instrumentation.waitForIdleSync()
    }

    private fun <T> ActivityScenario<MainActivity>.onModel(read: (WorkspaceViewModel) -> T): T {
        var value: T? = null
        onActivity { value = read(ViewModelProvider(it)[WorkspaceViewModel::class.java]) }
        return checkNotNull(value)
    }

    private fun ActivityScenario<MainActivity>.screen(): String =
        onModel { model ->
            val pane = checkNotNull(model.snapshot.value.focusedPane())
            val surface = pane.tabs.first { it.id == pane.activeTab }
            val lines =
                model
                    .session(surface.focusedSurface.toLong())
                    .session
                    ?.snapshot()
                    ?.lines
                    .orEmpty()
            lines.joinToString("\n") { spans -> spans.joinToString("") { it.text } }
        }

    private fun ActivityScenario<MainActivity>.write(text: String) =
        onModel { model ->
            val pane = checkNotNull(model.snapshot.value.focusedPane())
            val tab = pane.tabs.first { it.id == pane.activeTab }
            checkNotNull(model.session(tab.focusedSurface.toLong()).session).write(text.toByteArray())
        }

    /** Starts a program that shows each key it gets, such as `^[[D`. */
    private fun ActivityScenario<MainActivity>.showKeys() {
        waitUntil("the shell is ready") { screen().contains('$') }
        write("clear; echo ready; cat -v\n")
        waitUntil("cat runs") { screen().lines().any { it.trim() == "ready" } }
    }

    private fun count(
        text: String,
        part: String,
    ) = text.windowed(part.length).count { it == part }

    @Test
    fun aTapTypesTheKeyOnceAndACombinationWhole() {
        settings.updatePad {
            it.with(0, 0, PadKey(KeyChord(ctrl = true, key = "left"))).with(0, 2, PadKey(KeyChord(key = "y")))
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.showKeys()
            shot("pad-first")
            tap("Left")
            waitUntil("Left is typed") { scenario.screen().contains("^[[D") }
            tap("Ctrl+Left")
            waitUntil("Ctrl+Left is typed whole") { scenario.screen().contains("^[[1;5D") }
            tap("Y")
            waitUntil("a letter is typed in lower case") { scenario.screen().contains("y") }
            assertEquals(1, count(scenario.screen(), "^[[D"))
        }
    }

    @Test
    fun aFingerThatMovesMovesThePadAndTypesNothing() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.showKeys()
            val from = middle("Left")
            drag("Left", dx = -FAR, dy = 0f)
            waitUntil("the pad is at the left edge") { place().x == PadAxis.Start }
            waitUntil("Left moved from $from") { middle("Left").first < from.first }
            shot("pad-left")
            drag("Down", dx = 0f, dy = FAR)
            assertEquals(PadAxis.End, place().y)
            shot("pad-corner")
            drag("Up", dx = MIDWAY, dy = -MIDWAY)
            assertTrue(place().x is PadAxis.Free && place().y is PadAxis.Free)
            // Back where it started, a finger that moved still types nothing.
            val (x, y) = middle("Up")
            val down = SystemClock.uptimeMillis()
            touch(MotionEvent.ACTION_DOWN, down, x, y)
            touch(MotionEvent.ACTION_MOVE, down, x + MIDWAY, y)
            touch(MotionEvent.ACTION_MOVE, down, x, y)
            touch(MotionEvent.ACTION_UP, down, x, y)
            instrumentation.waitForIdleSync()
            // Typing now shows that what came before typed nothing.
            tap("Right")
            waitUntil("Right is typed") { scenario.screen().contains("^[[C") }
            for (key in listOf("^[[A", "^[[B", "^[[D")) assertEquals(key, 0, count(scenario.screen(), key))
        }
    }

    @Test
    fun aKeyHeldLongShowsItsNameAndTypesNothing() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.showKeys()
            val (x, y) = middle("Left")
            val down = SystemClock.uptimeMillis()
            touch(MotionEvent.ACTION_DOWN, down, x, y)
            waitUntil("the name shows") { shown("Left") }
            assertTrue(SystemClock.uptimeMillis() - down >= ViewConfiguration.getLongPressTimeout())
            shot("pad-held")
            touch(MotionEvent.ACTION_UP, down, x, y)
            waitUntil("the name goes") { !shown("Left") }
            tap("Right")
            waitUntil("Right is typed") { scenario.screen().contains("^[[C") }
            assertEquals(0, count(scenario.screen(), "^[[D"))
        }
    }

    @Test
    fun pagesScrollTheHistoryOfAShell() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitUntil("the shell is ready") { scenario.screen().contains('$') }
            scenario.write("clear; seq 1 300\n")
            waitUntil("the output is there") { scenario.screen().lines().any { it.trim() == "300" } }
            tap("PageUp")
            waitUntil("the history shows") { scenario.screen().lines().none { it.trim() == "300" } }
            tap("PageDown")
            waitUntil("the live screen is back") { scenario.screen().lines().any { it.trim() == "300" } }
        }
    }

    @Test
    fun aCombinationOfTheAppRunsItsActionAndTheToggleHidesThePad() {
        val chord =
            AppSettings
                .of(context)
                .keys.value[AppAction.NewTab]
                .first()
        settings.updatePad { it.with(0, 0, PadKey(chord)) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitUntil("the shell is ready") { scenario.screen().contains('$') }
            val before = scenario.onModel { it.snapshot.value.surfaces.size }
            tap(chord.label)
            waitUntil("a tab opens") { scenario.onModel { it.snapshot.value.surfaces.size } == before + 1 }
            assertNotEquals(null, bounds("Left"))
            waitUntil("there is a layout") {
                settings.layouts.value.active
                    .isNotEmpty()
            }
            settings.updateLayouts { all -> all.changed(all.active.single().id) { it.with(pad = false) } }
            waitUntil("the pad is gone") { bounds("Left") == null }
        }
    }

    private companion object {
        const val WAIT_MS = 10_000L
        const val STEP_MS = 50L
        const val FRAME_MS = 16L
        const val STEPS = 10

        /** Further than any screen is wide or high, and a way that ends clear of every edge. */
        const val FAR = 5_000f
        const val MIDWAY = 200f
    }
}
