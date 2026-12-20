package dev.tasty.android.workspace

import android.accessibilityservice.AccessibilityServiceInfo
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
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.ScreenSizes
import dev.tasty.android.settings.SizeEntry
import dev.tasty.android.settings.SizeSetup
import dev.tasty.android.ui.ScreenShots.shot
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Before
    fun firstSetup() {
        settings.replaceControls(EasyControls.FIRST, FloatingKeys.FIRST, emptyMap())
        settings.updateSizes { ScreenSizes() }
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
        instrumentation.uiAutomation.serviceInfo =
            instrumentation.uiAutomation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
    }

    @After
    fun putBack() {
        settings.updateSizes { ScreenSizes() }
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

    private fun onlySize(): SizeEntry {
        val entries = settings.sizes.value.entries
        return entries.single()
    }

    private fun turn(rotation: Int) = assertTrue(instrumentation.uiAutomation.setRotation(rotation))

    private fun waitForFirstSize() = waitUntil("the first size is kept") { settings.sizes.value.entries.size == 1 }

    private fun setUpFirst(setup: SizeSetup) = settings.updateSizes { ScreenSizes(first = setup) }

    @Test
    fun aSidebarHoldsTheLogoAndTheWorkspacesAndIsPutAwayAndOpened() {
        setUpFirst(
            SizeSetup(pad = false)
                .turned(Edge.Left, on = true, screen = 360)
                .added(Edge.Left, BayWidget.Logo)
                .added(Edge.Left, BayWidget.Workspaces)
                .turned(Edge.Bottom, on = true, screen = 360)
                .added(Edge.Bottom, BayWidget.Buttons),
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForFirstSize()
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
            waitUntil("one bay is away") { onlySize().setup.collapsed.size == 1 }
            shot("bay-away")
            val away = onlySize().setup.collapsed.single()
            press(context.getString(R.string.bay_open, text(away.label)))
            waitUntil("it is back") { onlySize().setup.collapsed.isEmpty() }
        }
    }

    @Test
    fun severalBaysPutAwayOpenFromAList() {
        val setup =
            SizeSetup(pad = false)
                .turned(Edge.Left, on = true, screen = 360)
                .turned(Edge.Bottom, on = true, screen = 360)
                .toggled(Edge.Left)
                .toggled(Edge.Bottom)
        setUpFirst(setup)
        ActivityScenario.launch(MainActivity::class.java).use {
            waitForFirstSize()
            press(text(R.string.bay_open_many))
            waitUntil("the list opens") { bounds(text(R.string.bay_bottom)) != null }
            shot("bay-open-many")
            press(text(R.string.bay_bottom))
            waitUntil("the bottom bar is open") {
                onlySize().setup.collapsed == listOf(Edge.Left)
            }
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
            assertEquals(1, settings.sizes.value.entries.size)
            assertEquals(0, onlySize().uses.size)
            turn(UiAutomation.ROTATION_FREEZE_0)
            SystemClock.sleep(REST_MS)
            assertEquals(null, bounds(title))
            turn(UiAutomation.ROTATION_FREEZE_90)
            waitUntil("the question opens again") { bounds(title) != null }
            press(text(R.string.size_new_same))
            waitUntil("the size shares") { onlySize().uses.size == 1 }
            SystemClock.sleep(REST_MS)
            assertEquals(null, bounds(title))
        }
    }

    @Test
    fun aSizeSetUpSeparatelyKeepsItsOwnBays() {
        ActivityScenario.launch(MainActivity::class.java).use {
            waitForFirstSize()
            turn(UiAutomation.ROTATION_FREEZE_90)
            press(text(R.string.size_new_own))
            waitUntil("there are two sizes") { settings.sizes.value.entries.size == 2 }
            val turned =
                settings.sizes.value.entries
                    .last()
                    .size
            settings.updateSizes { all ->
                all.changed(turned) {
                    it
                        .turned(Edge.Left, on = true, screen = turned.width)
                        .added(Edge.Left, BayWidget.Workspaces)
                }
            }
            waitUntil("the sidebar stands") { bounds(text(R.string.bay_collapse)) != null }
            shot("bay-landscape")
            turn(UiAutomation.ROTATION_FREEZE_0)
            waitUntil("the sidebar is gone upright") { bounds(text(R.string.bay_collapse)) == null }
            SystemClock.sleep(REST_MS)
            assertFalse(bounds(text(R.string.size_new_title)) != null)
            turn(UiAutomation.ROTATION_FREEZE_90)
            waitUntil("it stands again") { bounds(text(R.string.bay_collapse)) != null }
        }
    }

    @Test
    fun uprightTheWorkspacesDropDownFromTheirButton() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForFirstSize()
            assertEquals(SizeSetup.defaultFor(onlySize().size), onlySize().setup)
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
    fun aTurnedWindowCanTakeTheDefaultLayout() {
        ActivityScenario.launch(MainActivity::class.java).use {
            waitForFirstSize()
            turn(UiAutomation.ROTATION_FREEZE_90)
            waitUntil("the question opens") { bounds(text(R.string.size_new_default)) != null }
            shot("size-new-three")
            press(text(R.string.size_new_default))
            waitUntil("there are two sizes") { settings.sizes.value.entries.size == 2 }
            val turned =
                settings.sizes.value.entries
                    .last()
            assertTrue(turned.size.landscape)
            assertEquals(SizeSetup.defaultFor(turned.size), turned.setup)
            assertEquals(Edge.Left, turned.setup.bayOf(BayWidget.Workspaces))
            waitUntil("the sidebar stands") { bounds(text(R.string.bay_collapse)) != null }
            shot("default-landscape")
        }
    }

    @Test
    fun theKeyboardIsNoNewSize() {
        shell("settings put secure show_ime_with_hard_keyboard 1")
        setUpFirst(
            SizeSetup(pad = false)
                .turned(Edge.Left, on = true, screen = 360)
                .added(Edge.Left, BayWidget.Logo)
                .added(Edge.Left, BayWidget.Workspaces)
                .added(Edge.Left, BayWidget.Buttons),
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForFirstSize()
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
            assertEquals(1, settings.sizes.value.entries.size)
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
                press(text(R.string.size_new_own))
                waitUntil("there are two sizes") { settings.sizes.value.entries.size == 2 }
                assertTrue(
                    settings.sizes.value.entries
                        .last()
                        .size.split,
                )
            } finally {
                shot("size-split-after")
                shell("am force-stop com.android.settings")
            }
        }
    }

    private fun shell(command: String) {
        val out = instrumentation.uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(out).use { it.readBytes() }
    }

    private companion object {
        /** A window narrower than this has one slot for the buttons in a quarter of its width, in dp. */
        const val NARROW_WINDOW = 500

        const val WAIT_MS = 15_000L
        const val STEP_MS = 100L

        /** Longer than the app waits for a window to rest. */
        const val REST_MS = 2_000L
    }
}
