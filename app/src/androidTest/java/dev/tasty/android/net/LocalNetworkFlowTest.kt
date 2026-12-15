package dev.tasty.android.net

import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.tasty.android.AppNet
import dev.tasty.android.MainActivity
import dev.tasty.android.ui.remote.FeedbackAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * The local network permission as the user meets it: the system request window, answered with
 * its own buttons, while the activity is made again and while the gate starts another request,
 * also over the window of a failure screen's button. Each test needs a device where the permission
 * applies and is not held and has not been refused (API 37 after a clear of the app data), and
 * leaves it held, so in one run the first test runs and the other skips; a run of one test from
 * cleared app data names `freshAppData=true`, and the test then fails instead of being skipped.
 * The gate runs a turn of its own, without a connection.
 */
@RunWith(AndroidJUnit4::class)
class LocalNetworkFlowTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val gate = AppNet.of(context).gate
    private val permission = AndroidLocalNetworkPermission(context)
    private val freshAppData = InstrumentationRegistry.getArguments().getString("freshAppData") == "true"

    private fun waitFor(
        millis: Long = WAIT_MS,
        condition: () -> Boolean,
    ): Boolean {
        val end = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < end) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    /** The first button of the system request window with one of [ids], or null. */
    private fun button(ids: List<String>): AccessibilityNodeInfo? {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        for (owner in CONTROLLERS) {
            for (id in ids) {
                root.findAccessibilityNodeInfosByViewId("$owner:id/$id").firstOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun windowUp(): Boolean = button(DENY) != null

    private fun press(ids: List<String>) {
        assertTrue("a button of the system request", waitFor { button(ids) != null })
        val found = checkNotNull(button(ids))
        Log.i(TAG, "pressing ${found.viewIdResourceName}")
        assertTrue(found.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    /** Runs [block] on the main thread with the activity, made again or not, that is not stopped. */
    private fun <T> withActivity(block: (MainActivity) -> T): T {
        var activity: MainActivity? = null
        assertTrue(
            "an activity",
            waitFor {
                instrumentation.runOnMainSync {
                    val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                    activity =
                        listOf(Stage.RESUMED, Stage.PAUSED, Stage.STARTED)
                            .flatMap(monitor::getActivitiesInStage)
                            .filterIsInstance<MainActivity>()
                            .firstOrNull()
                }
                activity != null
            },
        )
        var result: T? = null
        instrumentation.runOnMainSync { result = block(checkNotNull(activity)) }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    /** Skips the test unless the permission applies and is not held; fails instead from cleared app data. */
    private fun assumeAsking() {
        val applies = Build.VERSION.SDK_INT >= 37 && permission.required() && !permission.granted()
        if (freshAppData) assertTrue("the permission applies and is not held", applies)
        assumeTrue("the permission does not apply or is held", applies)
    }

    @Test
    fun aGateRequestWhileTheButtonsWindowIsUpWaitsForIt() {
        assumeAsking()
        val checks = Executors.newCachedThreadPool()
        ActivityScenario.launch(MainActivity::class.java).use {
            gate.follow(AppEvent.Foreground(0))
            gate.beginTurn()
            try {
                // The button of a failure screen opens the window, with no generation.
                withActivity { main -> main.localNetwork.request() }
                assertTrue("the window is up", waitFor { windowUp() })
                val asked = checks.submit<Boolean> { gate.allow("lan.example", "192.168.0.2") }
                assertTrue(waitFor { gate.openGeneration != null })
                // No other window, and the gate request waits for the one on screen.
                Thread.sleep(SETTLE_MS)
                Log.i(TAG, "a gate request while the button's window is up: done=${asked.isDone}")
                assertFalse("the gate request waits for the window on screen", asked.isDone)
                press(DENY)
                assertFalse(asked.get(10, TimeUnit.SECONDS))
                Thread.sleep(SETTLE_MS)
                assertFalse("no window is left", windowUp())
                assertFalse(permission.granted())
                assertEquals(FeedbackAction.RequestPermission, withActivity { main -> main.localNetwork.action() })
            } finally {
                gate.endTurn()
                checks.shutdownNow()
            }
        }
        // Held, as the other test leaves it, so a run of either one after this one skips.
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, AndroidLocalNetworkPermission.NAME)
    }

    @Test
    fun theSystemRequestAcrossARecreationAndANewRequest() {
        assumeAsking()
        val checks = Executors.newCachedThreadPool()
        val ask = { checks.submit<Boolean> { gate.allow("lan.example", "192.168.0.2") } }
        ActivityScenario.launch(MainActivity::class.java).use {
            gate.follow(AppEvent.Foreground(0))
            gate.beginTurn()
            try {
                // The activity is made again while the window is up: the answer ends the same request.
                val first: Future<Boolean> = ask()
                assertTrue(waitFor { gate.openGeneration != null })
                val firstGeneration = checkNotNull(gate.openGeneration)
                assertTrue("the window is up", waitFor { windowUp() })
                withActivity { main -> main.recreate() }
                assertTrue("handed on", waitFor { gate.attachedRequester != null })
                assertEquals(firstGeneration, gate.openGeneration)
                assertTrue("the window is still up", waitFor { windowUp() })
                press(DENY)
                assertFalse(first.get(10, TimeUnit.SECONDS))
                assertNull(gate.openGeneration)
                val afterOne = withActivity { main -> main.localNetwork.action() }
                Log.i(TAG, "after one refusal: action=$afterOne")
                assertEquals(FeedbackAction.RequestPermission, afterOne)

                // The gate ends its request while the window is up, and starts another one.
                val second = ask()
                assertTrue(waitFor { gate.openGeneration.let { it != null && it > firstGeneration } })
                val secondGeneration = checkNotNull(gate.openGeneration)
                assertTrue("the window is up", waitFor { windowUp() })
                gate.endTurn()
                assertFalse(second.get(10, TimeUnit.SECONDS))
                gate.beginTurn()
                val third = ask()
                assertTrue(waitFor { gate.openGeneration.let { it != null && it > secondGeneration } })
                // No other window, and the request waits for the one on screen.
                Thread.sleep(SETTLE_MS)
                Log.i(TAG, "a new request while the window is up: done=${third.isDone} open=${gate.openGeneration}")
                assertFalse("the new request waits for the window on screen", third.isDone)
                press(DENY)
                assertFalse(third.get(10, TimeUnit.SECONDS))
                Thread.sleep(SETTLE_MS)
                assertFalse("no window is left", windowUp())
                val afterTwo = withActivity { main -> main.localNetwork.action() }
                Log.i(TAG, "after two refusals: action=$afterTwo")
                assertEquals(FeedbackAction.OpenSettings, afterTwo)

                // Given in the settings: the button tries again, and a check asks nothing.
                val ui = instrumentation.uiAutomation
                ui.grantRuntimePermission(context.packageName, AndroidLocalNetworkPermission.NAME)
                assertEquals(FeedbackAction.TryAgain, withActivity { main -> main.localNetwork.action() })
                assertTrue(ask().get(10, TimeUnit.SECONDS))
            } finally {
                gate.endTurn()
                checks.shutdownNow()
            }
        }
    }

    private companion object {
        const val TAG = "LocalNetworkFlow"
        const val WAIT_MS = 10_000L
        const val SETTLE_MS = 1_500L
        val CONTROLLERS = listOf("com.android.permissioncontroller", "com.google.android.permissioncontroller")
        val DENY = listOf("permission_deny_button", "permission_deny_and_dont_ask_again_button")
    }
}
