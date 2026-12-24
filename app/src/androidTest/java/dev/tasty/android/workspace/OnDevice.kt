package dev.tasty.android.workspace

import android.app.UiAutomation
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.MainActivity
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.ui.KeyboardSetting
import dev.tasty.android.ui.ScreenShots.shot
import org.junit.Assert.assertTrue

/**
 * A test of the app on the screen: it finds what is there, waits for it and touches it as a finger
 * does. What does not come in time leaves the picture [late].
 */
open class OnDevice(
    private val late: String,
) {
    protected val instrumentation = checkNotNull(InstrumentationRegistry.getInstrumentation())
    protected val context: Context = instrumentation.targetContext
    protected val settings = AppSettings.of(context)

    protected fun text(id: Int): String = context.getString(id)

    protected fun <T> ActivityScenario<MainActivity>.onModel(read: (WorkspaceViewModel) -> T): T {
        var value: T? = null
        onActivity { value = read(ViewModelProvider(it)[WorkspaceViewModel::class.java]) }
        return checkNotNull(value)
    }

    protected fun shell(command: String): String = KeyboardSetting.shell(command)

    protected fun turn(rotation: Int) = assertTrue(instrumentation.uiAutomation.setRotation(rotation))

    /**
     * Keeps the screen upright and waits for it: an app opened before that would first have the size it
     * is turned from. The system can write a rotation from before late, over the one asked for, so
     * upright counts once it lasts. The rotation of the screen does not tell, as the home screen in
     * front is upright either way.
     */
    protected fun standUpright() {
        var since: Long? = null
        waitUntil("the screen is kept upright") {
            val kept = UPRIGHT in shell("dumpsys window displays")
            if (!kept) turn(UiAutomation.ROTATION_FREEZE_0)
            since = if (kept) since ?: SystemClock.uptimeMillis() else null
            since?.let { SystemClock.uptimeMillis() - it >= UPRIGHT_MS } == true
        }
        instrumentation.waitForIdleSync()
    }

    /** Lets the device turn the screen again, once it is upright: the system keeps the rotation it is let go at. */
    protected fun letTurn() {
        standUpright()
        turn(UiAutomation.ROTATION_UNFREEZE)
    }

    /** Waits until the app kept the size it opened at, which is an upright one. */
    protected fun waitForFirstSize() {
        waitUntil("the first size is kept") { settings.layouts.value.sizes.size == 1 }
        val first =
            settings.layouts.value.sizes
                .single()
                .size
        check(!first.landscape) { "the app opened at $first" }
    }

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
    protected fun onScreen(): Sequence<AccessibilityNodeInfo> {
        instrumentation.waitForIdleSync()
        val device = instrumentation.uiAutomation
        // Before Android 14 only setting the service info again empties what is kept of the windows.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            device.clearCache()
        } else {
            device.serviceInfo = device.serviceInfo
        }
        val own = { root: AccessibilityNodeInfo? -> root?.packageName == context.packageName }
        val root = device.rootInActiveWindow?.takeIf(own) ?: device.windows.map { it.root }.firstOrNull(own)
        return root?.let { nodes(it) }.orEmpty()
    }

    /** Where what is called [name] is: by its text, its description or the label of its click. */
    protected fun bounds(name: String): Rect? {
        val node =
            onScreen().firstOrNull {
                it.text?.toString() == name || it.contentDescription?.toString() == name || clickLabel(it) == name
            }
        return node?.takeIf { it.refresh() }?.let { Rect().also(it::getBoundsInScreen) }
    }

    protected fun waitUntil(
        what: String,
        holds: () -> Boolean,
    ) {
        val end = SystemClock.uptimeMillis() + WAIT_MS
        while (!holds()) {
            if (SystemClock.uptimeMillis() >= end) {
                shot(late)
                error("not so in time: $what; the sizes are ${settings.layouts.value.sizes}")
            }
            SystemClock.sleep(STEP_MS)
        }
    }

    protected fun press(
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

    protected fun tap(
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

    /**
     * Writes [words] in the field that has the keys, at once: a key sent while the on-screen keyboard
     * comes in can be lost, and a keyboard for another script composes something else from it.
     */
    protected fun fill(words: String) {
        val field = onScreen().first { it.isEditable && it.isFocused }
        val arguments = Bundle()
        arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, words)
        assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments))
        instrumentation.waitForIdleSync()
    }

    private companion object {
        const val WAIT_MS = 15_000L
        const val STEP_MS = 100L

        /** Longer than the system takes to write a rotation it was asked for before. */
        const val UPRIGHT_MS = 2_000L

        /** What the window service says while the user's rotation is kept at the upright one. */
        const val UPRIGHT = "mUserRotationMode=USER_ROTATION_LOCKED mUserRotation=ROTATION_0"
    }
}
