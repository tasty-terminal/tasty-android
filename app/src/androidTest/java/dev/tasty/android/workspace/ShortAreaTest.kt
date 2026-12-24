package dev.tasty.android.workspace

import android.app.UiAutomation
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.MainActivity
import dev.tasty.android.core.PaneNode
import dev.tasty.android.core.SplitOrientation
import dev.tasty.android.seeWindows
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.Layout
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.QuickEntry
import dev.tasty.android.ui.KeyboardSetting
import dev.tasty.android.ui.ScreenShots.shot
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

/** The popups of the app over an open on-screen keyboard: a list always has a whole row that can be picked. */
@RunWith(AndroidJUnit4::class)
class ShortAreaTest : OnDevice("short-late") {
    private val keyboard = KeyboardSetting()
    private val density = context.resources.displayMetrics.density

    @Before
    fun firstSetup() {
        assumeTrue("a phone", context.resources.configuration.smallestScreenWidthDp < TABLET)
        settings.replaceControls(EasyControls.FIRST, FloatingKeys.FIRST, emptyMap())
        settings.updateLayouts { Layouts() }
        instrumentation.uiAutomation.seeWindows()
        standUpright()
        keyboard.show()
    }

    @After
    fun putBack() {
        keyboard.putBack()
        settings.replaceControls(EasyControls.FIRST, FloatingKeys.FIRST, emptyMap())
        settings.updateLayouts { Layouts() }
        letTurn()
    }

    /** The top of the keyboard on the screen, or null while it is closed. */
    private fun ActivityScenario<MainActivity>.keyboardTop(): Int? {
        var top: Int? = null
        onActivity {
            val decor = it.window.decorView
            val height =
                ViewCompat
                    .getRootWindowInsets(decor)
                    ?.getInsets(WindowInsetsCompat.Type.ime())
                    ?.bottom ?: 0
            top = if (height > 0) decor.height - height else null
        }
        return top
    }

    private fun ActivityScenario<MainActivity>.raiseKeyboard(): Int {
        waitUntil("the keyboard is up") {
            onActivity {
                val view = it.currentFocus ?: it.window.decorView
                WindowCompat.getInsetsController(it.window, view).show(WindowInsetsCompat.Type.ime())
            }
            SystemClock.sleep(REST_MS)
            keyboardTop() != null
        }
        return checkNotNull(keyboardTop())
    }

    /** Where the row called [name] is, when all of it is in view over [bottom] and it can be picked. */
    private fun wholeRow(
        name: String,
        bottom: Int,
    ): Rect? {
        val words = onScreen().firstOrNull { it.text?.toString() == name && it.isVisibleToUser } ?: return null
        val row = generateSequence(words) { it.parent }.firstOrNull { it.isClickable } ?: return null
        val at = Rect().also(row::getBoundsInScreen)
        val whole = at.height() >= (ROW * density).roundToInt() - 1 && at.bottom <= bottom
        return at.takeIf { whole && row.isEnabled }
    }

    /** Drags the list under [at] so that it moves by one row, down when [forward]. */
    private fun drag(
        at: Rect,
        forward: Boolean = true,
    ) {
        val by = (ROW + SLOP) * density * if (forward) -1 else 1
        val down = SystemClock.uptimeMillis()

        fun send(
            action: Int,
            share: Float,
        ) {
            val y = at.exactCenterY() + by * share
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, at.exactCenterX(), y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
            event.recycle()
        }
        send(MotionEvent.ACTION_DOWN, 0f)
        for (step in 1..STEPS) {
            SystemClock.sleep(STEP_MS)
            send(MotionEvent.ACTION_MOVE, step.toFloat() / STEPS)
        }
        // It lies still before it is let go, so the list is not thrown.
        SystemClock.sleep(STILL_MS)
        send(MotionEvent.ACTION_UP, 1f)
        SystemClock.sleep(STILL_MS)
    }

    /** Drags from the first of [names] in view until each was whole in view, in their order. */
    private fun reachAll(
        names: List<String>,
        bottom: Int,
    ) {
        var at = checkNotNull(names.firstNotNullOfOrNull { wholeRow(it, bottom) }) { "no row can be picked" }
        for (name in names) {
            var drags = 0
            while (wholeRow(name, bottom) == null) {
                check(drags++ < names.size * 2) { "$name is not reached" }
                drag(at)
            }
            at = checkNotNull(wholeRow(name, bottom))
        }
    }

    /** Has [count] active layouts, none like the defaults of a turned window, and turns it. */
    private fun ActivityScenario<MainActivity>.askTurned(count: Int): List<String> {
        waitForFirstSize()
        settings.updateLayouts { first ->
            val more =
                List(count - 1) { Layout("m$it", "Extra ${it + 1}", LayoutSetup.of(easy = it % 2 == 0, list = it > 1)) }
            first.copy(active = first.active + more)
        }
        turn(UiAutomation.ROTATION_FREEZE_90)
        waitUntil("the question opens") { bounds(text(R.string.size_new_title)) != null }
        return settings.layouts.value.active
            .map { it.name }
    }

    @Test
    fun theQuestionOfANewSizeHasARowOverTheKeyboard() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val layouts = scenario.askTurned(2)
            val bottom = scenario.raiseKeyboard()
            shot("short-size-two")
            val defaults = text(R.string.size_defaults_landscape)
            assertTrue(wholeRow(defaults, bottom) != null)
            reachAll(listOf(defaults) + layouts, bottom)
            shot("short-size-two-end")
            press(layouts.last())
            waitUntil("the size is answered") { settings.layouts.value.sizes.size == 2 }
        }
    }

    @Test
    fun withFiveLayoutsTheQuestionOpensAtTheFirstThatCanBePicked() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val layouts = scenario.askTurned(Layouts.MAX_ACTIVE)
            val bottom = scenario.raiseKeyboard()
            shot("short-size-five")
            val first = checkNotNull(wholeRow(layouts.first(), bottom))
            // The defaults are over it, and cannot be picked.
            drag(first, forward = false)
            waitUntil("the defaults are in view") { bounds(text(R.string.size_defaults_landscape)) != null }
            shot("short-size-five-top")
            assertEquals(null, wholeRow(text(R.string.size_defaults_landscape), bottom))
            drag(first)
            reachAll(layouts, bottom)
            // The screen is made anew upside down, with the question open.
            turn(UiAutomation.ROTATION_FREEZE_270)
            SystemClock.sleep(REST_MS)
            waitUntil("the question is open") { onScreen().any { it.text?.toString() in layouts } }
            val under = scenario.raiseKeyboard()
            shot("short-size-five-turned")
            assertTrue(layouts.any { wholeRow(it, under) != null })
        }
    }

    @Test
    fun theTastyMenuOpensAtItsFirstWorkspace() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            press(scenario.askTurned(2).first())
            waitUntil("the question closes") { bounds(text(R.string.size_new_title)) == null }
            val bottom = scenario.raiseKeyboard()
            press(text(R.string.menu_open))
            SystemClock.sleep(REST_MS)
            shot("short-menu")
            val name =
                scenario.onModel { model ->
                    model.snapshot.value.workspaces
                        .first()
                        .name
                }
            val row = checkNotNull(wholeRow(name, bottom))
            var drags = 0
            while (wholeRow(text(R.string.settings_title), bottom) == null) {
                check(drags++ < MENU_ROWS) { "Settings is not reached" }
                drag(row)
            }
        }
    }

    /** Has the app lay itself out as over a keyboard that is [by] pixels higher. */
    private fun ActivityScenario<MainActivity>.raiseKeyboardBy(by: Int) =
        onActivity {
            val decor = it.window.decorView
            val now = checkNotNull(ViewCompat.getRootWindowInsets(decor))
            val ime = now.getInsets(WindowInsetsCompat.Type.ime())
            val higher = Insets.of(ime.left, ime.top, ime.right, ime.bottom + by)
            val insets = WindowInsetsCompat.Builder(now).setInsets(WindowInsetsCompat.Type.ime(), higher).build()
            ViewCompat.dispatchApplyWindowInsets(decor, insets)
        }

    @Test
    fun theTastyMenuAtItsHeadingGoesToAWorkspaceWhenTheKeyboardGrows() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            press(scenario.askTurned(2).first())
            waitUntil("the question closes") { bounds(text(R.string.size_new_title)) == null }
            val bottom = scenario.raiseKeyboard()
            press(text(R.string.menu_open))
            SystemClock.sleep(REST_MS)
            val name =
                scenario.onModel { model ->
                    model.snapshot.value.workspaces
                        .first()
                        .name
                }
            drag(checkNotNull(wholeRow(name, bottom)), forward = false)
            assertEquals("the heading is over it", null, wholeRow(name, bottom))
            // One row fits before and after.
            val by = (GROWS * density).roundToInt()
            scenario.raiseKeyboardBy(by)
            waitUntil("the workspace is in view") { wholeRow(name, bottom - by) != null }
            shot("short-menu-grown")
        }
    }

    @Test
    fun theWorkspacesUnderMoreKeepTheRowThatMakesOne() {
        // The first buttons have a menu that some languages call the same as the list.
        settings.updateEasy { it.copy(buttons = listOf(QuickEntry.Run(AppAction.ToggleFloatingKeys))) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            press(scenario.askTurned(2).first())
            waitUntil("the question closes") { bounds(text(R.string.size_new_title)) == null }
            // An eighth of the window has one slot for the buttons.
            repeat(3) { count ->
                val last =
                    scenario.onModel { model ->
                        model.snapshot.value.layout.nodes
                            .filterIsInstance<PaneNode.Pane>()
                            .maxOf { it.id.toLong() }
                    }
                scenario.onModel { it.splitPane(last, SplitOrientation.SIDE_BY_SIDE) }
                waitUntil("there is a pane more") {
                    scenario.onModel { m ->
                        m.snapshot.value.layout.nodes
                            .count { it is PaneNode.Pane } == count + 2
                    }
                }
            }
            val bottom = scenario.raiseKeyboard()
            press(text(R.string.qa_more))
            var drags = 0
            SystemClock.sleep(REST_MS)
            while (wholeRow(text(R.string.bay_workspaces), bottom) == null) {
                check(drags++ < MENU_ROWS) { "the workspaces are not reached" }
                drag(checkNotNull(anyRow(bottom)))
            }
            press(text(R.string.bay_workspaces))
            SystemClock.sleep(REST_MS)
            shot("short-workspaces")
            val name =
                scenario.onModel { model ->
                    model.snapshot.value.workspaces
                        .first()
                        .name
                }
            assertTrue(wholeRow(name, bottom) != null)
            assertTrue(wholeRow(text(R.string.workspace_new), bottom) != null)
        }
    }

    /** A row of the list in view that can be picked. */
    private fun anyRow(bottom: Int): Rect? =
        onScreen()
            .filter { it.isClickable && it.isEnabled }
            .map { node: AccessibilityNodeInfo -> Rect().also(node::getBoundsInScreen) }
            .firstOrNull { it.height() in rowHeights && it.bottom <= bottom && it.width() > ROW * density * 3 }

    private val rowHeights = (ROW * density).roundToInt().let { it - 1..it + 1 }

    /** Presses [name], which can be further down in the list or on the page. */
    private fun pressFar(name: String) {
        SystemClock.sleep(REST_MS)
        val middle = Rect().also { all -> onScreen().first().getBoundsInScreen(all) }
        var drags = 0
        while (bounds(name) == null) {
            check(drags++ < MENU_ROWS) { "$name is not reached" }
            drag(middle)
        }
        press(name)
    }

    private fun ActivityScenario<MainActivity>.openRename(name: String) {
        press(text(R.string.menu_open))
        pressFar(text(R.string.settings_title))
        pressFar(text(R.string.size_title))
        pressFar(name)
        pressFar(text(R.string.layout_name))
        waitUntil("the field has the keys") { onScreen().any { it.isEditable && it.isFocused } }
        waitUntil("the keyboard is up") { keyboardTop() != null }
        SystemClock.sleep(REST_MS)
    }

    @Test
    fun theNamePopupStandsOverTheKeyboardUpright() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForFirstSize()
            scenario.openRename(
                settings.layouts.value.active
                    .single()
                    .name,
            )
            val bottom = checkNotNull(scenario.keyboardTop())
            shot("name-upright")
            assertTrue(checkNotNull(bounds(text(R.string.btn_save))).bottom <= bottom)
            fill("a".repeat(Layouts.MAX_NAME + 1))
            SystemClock.sleep(REST_MS)
            shot("name-upright-long")
            val most = Layouts.MAX_NAME
            val tooLong = context.resources.getQuantityString(R.plurals.name_too_long, most, most)
            assertTrue(checkNotNull(bounds(tooLong)).bottom <= bottom)
            assertTrue(checkNotNull(bounds(text(R.string.btn_save))).bottom <= bottom)
        }
    }

    @Test
    fun theNamePopupOnItsSide() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            press(scenario.askTurned(2).first())
            waitUntil("the question closes") { bounds(text(R.string.size_new_title)) == null }
            scenario.openRename("Extra 1")
            shot("name-across")
            val bottom = checkNotNull(scenario.keyboardTop())
            val least = (ROW * density).roundToInt() - 1

            fun isWhole(at: Rect?) = at != null && at.height() >= least && at.bottom <= bottom

            fun field() = onScreen().firstOrNull { it.isEditable }?.let { Rect().also(it::getBoundsInScreen) }
            assertTrue("the field", isWhole(field()))
            for (name in listOf(R.string.btn_save, R.string.btn_cancel)) {
                assertTrue("the button ${text(name)}", wholeRow(text(name), bottom) != null)
            }
            fill("a".repeat(Layouts.MAX_NAME + 1))
            SystemClock.sleep(REST_MS)
            shot("name-across-long")
            assertTrue("the field over its reason", isWhole(field()))
            val most = Layouts.MAX_NAME
            val tooLong = context.resources.getQuantityString(R.plurals.name_too_long, most, most)
            assertTrue("the reason", checkNotNull(bounds(tooLong)).bottom <= bottom)
        }
    }

    private companion object {
        /** A row of a list popup, in dp. */
        const val ROW = 48

        /** How far a finger goes before it drags, in dp. */
        const val SLOP = 8
        const val STEPS = 8
        const val STEP_MS = 16L
        const val STILL_MS = 400L
        const val REST_MS = 1_500L

        /** How much higher a keyboard grows, in dp. */
        const val GROWS = 20

        /** More drags than the rows of a menu. */
        const val MENU_ROWS = 20

        /** The least width of a tablet, in dp. */
        const val TABLET = 600
    }
}
