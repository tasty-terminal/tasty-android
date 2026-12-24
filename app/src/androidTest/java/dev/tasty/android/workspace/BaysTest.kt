package dev.tasty.android.workspace

import android.app.UiAutomation
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.MainActivity
import dev.tasty.android.core.PaneNode
import dev.tasty.android.core.SplitOrientation
import dev.tasty.android.seeWindows
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.Layout
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.ScreenSize
import dev.tasty.android.settings.SizeChoice
import dev.tasty.android.ui.ScreenShots.shot
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The bays around the workspace and the question a new screen size opens, on a device: with touches
 * as a finger makes them, and with the screen turned.
 */
@RunWith(AndroidJUnit4::class)
class BaysTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val settings = AppSettings.of(context)

    /** What [KEYBOARD] was before the test, "null" when it was not set. */
    private var keyboardBefore = "null"

    @Before
    fun firstSetup() {
        settings.replaceControls(EasyControls.FIRST, FloatingKeys.FIRST, emptyMap())
        settings.updateLayouts { Layouts() }
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
        instrumentation.uiAutomation.seeWindows()
        // An on-screen keyboard an earlier test asked for would leave a turned window no room for a list.
        keyboardBefore = shell("settings get secure $KEYBOARD").trim()
        shell("settings put secure $KEYBOARD 0")
    }

    @After
    fun putBack() {
        val unset = keyboardBefore == "null"
        shell(if (unset) "settings delete secure $KEYBOARD" else "settings put secure $KEYBOARD $keyboardBefore")
        settings.updateLayouts { Layouts() }
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE)
    }

    private fun text(id: Int) = context.getString(id)

    private fun nodes(root: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> =
        sequence {
            yield(root)
            for (i in 0 until root.childCount) root.getChild(i)?.let { yieldAll(nodes(it)) }
        }

    private fun clickLabel(node: AccessibilityNodeInfo): String? =
        node.actionList
            .firstOrNull { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            ?.label
            ?.toString()

    /**
     * Everything in the app's window: the active one, or beside another app one of those on screen.
     * It is read anew, as a node kept from before a popup opened does not hold the popup.
     */
    private fun onScreen(): Sequence<AccessibilityNodeInfo> {
        instrumentation.waitForIdleSync()
        val device = instrumentation.uiAutomation
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) device.clearCache()
        val own = { root: AccessibilityNodeInfo? -> root?.packageName == context.packageName }
        val root = device.rootInActiveWindow?.takeIf(own) ?: device.windows.map { it.root }.firstOrNull(own)
        return root?.let { nodes(it) }.orEmpty()
    }

    /** Where what is called [name] is: by its text, its description or the label of its click. */
    private fun bounds(name: String): Rect? {
        val node =
            onScreen().firstOrNull {
                it.text?.toString() == name || it.contentDescription?.toString() == name || clickLabel(it) == name
            }
        return node?.takeIf { it.refresh() }?.let { Rect().also(it::getBoundsInScreen) }
    }

    private fun waitUntil(
        what: String,
        holds: () -> Boolean,
    ) {
        val end = SystemClock.uptimeMillis() + WAIT_MS
        while (!holds()) {
            if (SystemClock.uptimeMillis() >= end) {
                shot("bays-late")
                error("not so in time: $what")
            }
            SystemClock.sleep(STEP_MS)
        }
    }

    private fun press(
        name: String,
        millis: Long = 0,
    ) {
        // A popup moves while the keyboard comes in: it is pressed where it rests.
        var at: Rect? = null
        waitUntil("$name is there and rests") {
            val before = at
            at = bounds(name)
            at != null && at == before
        }
        tap(checkNotNull(at), millis)
    }

    private fun tap(
        at: Rect,
        millis: Long = 0,
    ) {
        val down = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event =
                MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, at.exactCenterX(), at.exactCenterY(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
            event.recycle()
            if (action == MotionEvent.ACTION_DOWN && millis > 0) SystemClock.sleep(millis)
        }
        instrumentation.waitForIdleSync()
    }

    private fun <T> ActivityScenario<MainActivity>.onModel(read: (WorkspaceViewModel) -> T): T {
        var value: T? = null
        onActivity { value = read(ViewModelProvider(it)[WorkspaceViewModel::class.java]) }
        return checkNotNull(value)
    }

    private fun ActivityScenario<MainActivity>.names(): List<String> =
        onModel { model ->
            model.snapshot.value.workspaces
                .map { it.name }
        }

    private fun onlySize(): SizeChoice {
        val sizes = settings.layouts.value.sizes
        return sizes.single()
    }

    private fun onlyLayout(): Layout {
        val active = settings.layouts.value.active
        return active.single()
    }

    private fun turn(rotation: Int) = assertTrue(instrumentation.uiAutomation.setRotation(rotation))

    private fun waitForFirstSize() = waitUntil("the first size is kept") { settings.layouts.value.sizes.size == 1 }

    /** Waits for the layout of the first size and has it hold [setup]. */
    private fun setUpFirst(setup: LayoutSetup) {
        waitForFirstSize()
        settings.updateLayouts { it.reset(onlyLayout().id, setup) }
    }

    @Test
    fun aSidebarHoldsTheLogoAndTheWorkspacesAndIsPutAwayAndOpened() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            setUpFirst(
                LayoutSetup
                    .of(pad = false)
                    .turned(Edge.Left, on = true, screen = 360)
                    .added(Edge.Left, BayWidget.Logo)
                    .added(Edge.Left, BayWidget.Workspaces)
                    .turned(Edge.Bottom, on = true, screen = 360)
                    .added(Edge.Bottom, BayWidget.Buttons),
            )
            waitUntil("the bars stand") { bounds(text(R.string.bay_collapse)) != null }
            shot("bays")
            // The logo left the tab bar, and the menu opens from the sidebar.
            assertEquals(null, bounds(text(R.string.menu_open)))
            press(text(R.string.workspace_new))
            waitUntil("there are two workspaces") { scenario.names().size == 2 }
            val (first, second) = scenario.names()
            press(first)
            waitUntil("the first is on screen") {
                scenario.onModel { m -> m.snapshot.value.let { it.activeWorkspace == it.workspaces[0].id } }
            }
            press(second, millis = ViewConfiguration.getLongPressTimeout() * 2L)
            waitUntil("the menu opens") { bounds(text(R.string.bay_rename_workspace)) != null }
            shot("bay-workspace-menu")
            assertTrue(scenario.onModel { m -> m.snapshot.value.let { it.activeWorkspace == it.workspaces[0].id } })
            press(text(R.string.bay_rename_workspace))
            waitUntil("the field has the keys") { onScreen().any { it.isEditable && it.isFocused } }
            instrumentation.sendStringSync("build")
            waitUntil("the name is typed") { onScreen().any { it.isEditable && it.text?.toString() == "build" } }
            shot("bay-rename")
            press(text(R.string.btn_save))
            waitUntil("the second is renamed") { scenario.names() == listOf(first, "build") }

            press(text(R.string.bay_collapse))
            waitUntil("one bay is away") { onlySize().collapsed.size == 1 }
            shot("bay-away")
            val away = onlySize().collapsed.single()
            press(context.getString(R.string.bay_open, text(away.label)))
            waitUntil("it is back") { onlySize().collapsed.isEmpty() }
        }
    }

    @Test
    fun severalBaysPutAwayOpenFromAList() {
        ActivityScenario.launch(MainActivity::class.java).use {
            setUpFirst(
                LayoutSetup
                    .of(pad = false)
                    .turned(Edge.Left, on = true, screen = 360)
                    .turned(Edge.Bottom, on = true, screen = 360),
            )
            val size = onlySize().size
            settings.updateLayouts { layouts -> layouts.toggled(size, Edge.Left).toggled(size, Edge.Bottom) }
            press(text(R.string.bay_open_many))
            waitUntil("the list opens") { bounds(text(R.string.bay_bottom)) != null }
            shot("bay-open-many")
            press(text(R.string.bay_bottom))
            waitUntil("the bottom bar is open") { onlySize().collapsed == setOf(Edge.Left) }
        }
    }

    @Test
    fun aNewSizeIsAskedAboutUntilItIsAnswered() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val title = text(R.string.size_new_title)
            waitForFirstSize()
            assertEquals(null, bounds(title))
            turn(UiAutomation.ROTATION_FREEZE_90)
            waitUntil("the question opens") { bounds(title) != null }
            shot("size-new")
            // Going back answers nothing: it is asked again the next time.
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            waitUntil("the question closes") { bounds(title) == null }
            assertEquals(listOf(onlySize().size), settings.layouts.value.sizesOf(onlyLayout().id))
            turn(UiAutomation.ROTATION_FREEZE_0)
            SystemClock.sleep(REST_MS)
            assertEquals(null, bounds(title))
            turn(UiAutomation.ROTATION_FREEZE_90)
            waitUntil("the question opens again") { bounds(title) != null }
            press(onlyLayout().name)
            waitUntil("both sizes show the layout") {
                val all = settings.layouts.value
                all.sizesOf(onlyLayout().id).size == 2
            }
            SystemClock.sleep(REST_MS)
            assertEquals(null, bounds(title))
        }
    }

    /** Closes the question a new size opened without an answer, and puts the left sidebar away. */
    private fun ActivityScenario<MainActivity>.putAwayUnanswered() {
        waitUntil("the question opens") { bounds(text(R.string.size_new_title)) != null }
        onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitUntil("the question closes") { bounds(text(R.string.size_new_title)) == null }
        press(text(R.string.bay_collapse))
        waitUntil("the sidebar is away") { bounds(text(R.string.bay_collapse)) == null }
    }

    private fun setUpSidebar() = setUpFirst(LayoutSetup.of(pad = false).turned(Edge.Left, on = true, screen = 360))

    @Test
    fun aBarPutAwayAtASizeWithoutAnAnswerIsAwayInThatWindowOnly() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            setUpSidebar()
            val upright = onlySize()
            turn(UiAutomation.ROTATION_FREEZE_90)
            scenario.putAwayUnanswered()
            shot("size-unanswered-away")
            assertEquals(upright, onlySize())
            // The screen is made anew at the same size, by the system and by turning it over.
            scenario.recreate()
            SystemClock.sleep(REST_MS)
            assertTrue(bounds(context.getString(R.string.bay_open, text(R.string.bay_left))) != null)
            assertEquals(null, bounds(text(R.string.size_new_title)))
            turn(UiAutomation.ROTATION_FREEZE_270)
            SystemClock.sleep(REST_MS)
            assertTrue(bounds(context.getString(R.string.bay_open, text(R.string.bay_left))) != null)
            assertEquals(upright, onlySize())
            turn(UiAutomation.ROTATION_FREEZE_0)
            waitUntil("upright the sidebar stands") { bounds(text(R.string.bay_collapse)) != null }
            SystemClock.sleep(REST_MS)
            assertEquals(upright, onlySize())
            // The size is asked about again, and what was put away there is forgotten.
            turn(UiAutomation.ROTATION_FREEZE_90)
            waitUntil("the question opens again") { bounds(text(R.string.size_new_title)) != null }
            press(onlyLayout().name)
            waitUntil("there are two sizes") { settings.layouts.value.sizes.size == 2 }
            val sizes = settings.layouts.value.sizes
            assertEquals(listOf(emptySet<Edge>(), emptySet()), sizes.map { it.collapsed })
        }
    }

    @Test
    fun aBarPutAwayAfterTheLastSizeWasForgottenKeepsNoSize() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            setUpSidebar()
            val upright = onlySize().size
            turn(UiAutomation.ROTATION_FREEZE_90)
            waitUntil("the question opens") { bounds(text(R.string.size_new_title)) != null }
            settings.updateLayouts { it.forgotten(upright, window = ScreenSize(upright.height, upright.width)) }
            scenario.putAwayUnanswered()
            SystemClock.sleep(REST_MS)
            assertEquals(emptyList<SizeChoice>(), settings.layouts.value.sizes)
        }
    }

    @Test
    fun uprightTheWorkspacesDropDownFromTheirButton() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForFirstSize()
            assertEquals(LayoutSetup.defaultFor(onlySize().size), onlyLayout().setup)
            val button = text(R.string.bay_workspaces)
            shot("default-portrait")
            press(button)
            press(text(R.string.workspace_new))
            waitUntil("there are two workspaces") { scenario.names().size == 2 }
            val (first, second) = scenario.names()
            waitUntil("the list is closed") { bounds(text(R.string.workspace_new)) == null }
            press(button)
            waitUntil("the list is open") { bounds(text(R.string.workspace_new)) != null }
            shot("workspace-list")
            press(first)
            waitUntil("the first is on screen") {
                scenario.onModel { m -> m.snapshot.value.let { it.activeWorkspace == it.workspaces[0].id } }
            }
            press(button)
            press(second, millis = ViewConfiguration.getLongPressTimeout() * 2L)
            waitUntil("its menu opens") { bounds(text(R.string.bay_rename_workspace)) != null }
            shot("workspace-list-menu")
            assertTrue(scenario.onModel { m -> m.snapshot.value.let { it.activeWorkspace == it.workspaces[0].id } })
        }
    }

    @Test
    fun theWorkspaceListGoesUnderMoreInANarrowPane() {
        assumeTrue(context.resources.configuration.screenWidthDp < NARROW_WINDOW)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForFirstSize()
            // A quarter of the window has one slot for the buttons on every phone.
            val panes = {
                scenario.onModel { model ->
                    model.snapshot.value.layout.nodes
                        .filterIsInstance<PaneNode.Pane>()
                        .map { it.id.toLong() }
                }
            }
            val first = panes().single()
            scenario.onModel { it.splitPane(first, SplitOrientation.SIDE_BY_SIDE) }
            waitUntil("there are two panes") { panes().size == 2 }
            val second = panes().single { it != first }
            scenario.onModel { it.splitPane(second, SplitOrientation.SIDE_BY_SIDE) }
            waitUntil("there are three panes") { panes().size == 3 }
            press(text(R.string.qa_more))
            waitUntil("the rows of the buttons are there") { bounds(text(R.string.bay_workspaces)) != null }
            shot("workspace-list-more")
            press(text(R.string.bay_workspaces))
            waitUntil("the list is in their place") { bounds(text(R.string.workspace_new)) != null }
            shot("workspace-list-in-more")
            press(text(R.string.workspace_new))
            waitUntil("there are two workspaces") { scenario.names().size == 2 }
        }
    }

    @Test
    fun aTurnedWindowCanTakeTheDefaultsAsALayoutOfItsOwn() {
        ActivityScenario.launch(MainActivity::class.java).use {
            waitForFirstSize()
            val first = onlyLayout()
            assertEquals(text(R.string.layout_name_portrait), first.name)
            turn(UiAutomation.ROTATION_FREEZE_90)
            press(text(R.string.size_defaults_landscape))
            waitUntil("there are two layouts") { settings.layouts.value.active.size == 2 }
            val (kept, made) = settings.layouts.value.active
            assertEquals(first, kept)
            assertEquals(text(R.string.layout_name_landscape), made.name)
            val turned = settings.layouts.value.sizesOf(made.id)
            assertTrue(turned.single().landscape)
            assertEquals(LayoutSetup.defaultFor(turned.single()), made.setup)
            waitUntil("the sidebar stands") { bounds(text(R.string.bay_collapse)) != null }
            shot("default-landscape")
            press(text(R.string.bay_collapse))
            waitUntil("the sidebar is away") { bounds(text(R.string.bay_collapse)) == null }
            turn(UiAutomation.ROTATION_FREEZE_0)
            waitUntil("upright the list is there") { bounds(text(R.string.bay_workspaces)) != null }
            SystemClock.sleep(REST_MS)
            assertEquals(null, bounds(text(R.string.size_new_title)))
            // Turned again it asks nothing, and the sidebar is still away.
            turn(UiAutomation.ROTATION_FREEZE_90)
            // A tap while the screen still turns does not reach the app.
            waitUntil("the window rests") {
                val sizes = settings.layouts.value.sizes
                sizes.first().size.landscape
            }
            press(context.getString(R.string.bay_open, text(R.string.bay_left)))
            waitUntil("the sidebar stands again") { bounds(text(R.string.bay_collapse)) != null }
        }
    }

    @Test
    fun theKeyboardIsNoNewSize() {
        shell("settings put secure $KEYBOARD 1")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            setUpFirst(
                LayoutSetup
                    .of(pad = false)
                    .turned(Edge.Left, on = true, screen = 360)
                    .added(Edge.Left, BayWidget.Logo)
                    .added(Edge.Left, BayWidget.Workspaces)
                    .added(Edge.Left, BayWidget.Buttons),
            )
            waitUntil("the sidebar stands") { bounds(text(R.string.bay_collapse)) != null }
            var screen = Rect()
            scenario.onActivity { screen = Rect(0, 0, it.window.decorView.width, it.window.decorView.height) }
            tap(screen)
            waitUntil("the keyboard is up") {
                var up = false
                scenario.onActivity {
                    up =
                        it.window.decorView.rootWindowInsets
                            .isVisible(WindowInsets.Type.ime())
                }
                up
            }
            SystemClock.sleep(REST_MS)
            shot("bays-keyboard")
            assertEquals(null, bounds(text(R.string.size_new_title)))
            assertTrue(bounds(text(R.string.bay_collapse)) != null)
            assertEquals(1, settings.layouts.value.sizes.size)
        }
    }

    @Test
    fun aWindowBesideAnotherAppIsANewSize() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForFirstSize()
            scenario.onActivity {
                val beside = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT
                it.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(beside))
            }
            try {
                waitUntil("the question opens") { bounds(text(R.string.size_new_title)) != null }
                shot("size-split")
                press(onlyLayout().name)
                waitUntil("there are two sizes") { settings.layouts.value.sizes.size == 2 }
                val met = settings.layouts.value.sizesAsMet
                assertTrue(met.last().size.split)
            } finally {
                shot("size-split-after")
                shell("am force-stop com.android.settings")
            }
        }
    }

    @Test
    fun aBarPutAwayBesideAnotherAppStandsInTheWholeWindow() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            setUpSidebar()
            val whole = onlySize()
            scenario.onActivity {
                val beside = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT
                it.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(beside))
            }
            try {
                scenario.putAwayUnanswered()
                shot("size-split-away")
                assertEquals(whole, onlySize())
            } finally {
                shell("am force-stop com.android.settings")
            }
        }
    }

    private fun shell(command: String): String {
        val out = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(out).use { it.readBytes().decodeToString() }
    }

    private companion object {
        /** Whether the on-screen keyboard shows beside the emulator's hardware one. */
        const val KEYBOARD = "show_ime_with_hard_keyboard"

        /** A window narrower than this has one slot for the buttons in a quarter of its width, in dp. */
        const val NARROW_WINDOW = 500

        const val WAIT_MS = 15_000L
        const val STEP_MS = 100L

        /** Longer than the app waits for a window to rest. */
        const val REST_MS = 2_000L
    }
}
