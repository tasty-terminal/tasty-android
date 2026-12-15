package dev.tasty.android.net

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.AppNet
import dev.tasty.android.MainActivity
import dev.tasty.android.ui.remote.FeedbackAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * The system request of the local network permission from the activity, on a device where the
 * permission applies and is not held (API 37 after a clear of the app data). It runs the app's
 * own gate in a turn of its own, without a connection: a refusal (the request closed with back),
 * a late result of an earlier request, and a grant. A run from cleared app data names
 * `freshAppData=true`, and the test then fails instead of being skipped when the permission is
 * held or does not apply. It saves a screenshot of the system request in the screenshot folder
 * under the app's external files ([SHOTS_DIR]).
 */
@RunWith(AndroidJUnit4::class)
class LocalNetworkRequestTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val gate = AppNet.of(context).gate
    private val permission = AndroidLocalNetworkPermission(context)
    private val freshAppData = InstrumentationRegistry.getArguments().getString("freshAppData") == "true"

    private fun waitFor(condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < end) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    private fun shot(name: String) {
        Thread.sleep(1500)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        val dir = File(checkNotNull(context.getExternalFilesDir(null)), SHOTS_DIR).apply { mkdirs() }
        File(dir, "api${Build.VERSION.SDK_INT}-$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private fun back() {
        assertTrue(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
    }

    @Test
    fun aRefusedALateAndAGrantedRequest() {
        val applies = permission.required() && !permission.granted()
        if (freshAppData) assertTrue("the permission applies and is not held", applies)
        assumeTrue("the permission does not apply or is held", applies)
        val checks = Executors.newSingleThreadExecutor()
        val ask = { checks.submit<Boolean> { gate.allow("lan.example", "192.168.0.2") } }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var activity: MainActivity? = null
            scenario.onActivity { activity = it }
            val shown = checkNotNull(activity)
            gate.follow(AppEvent.Foreground(0))
            gate.beginTurn()
            try {
                // Refused: back closes the system request with no grant.
                val first: Future<Boolean> = ask()
                assertTrue(waitFor { gate.openGeneration != null })
                val firstGeneration = checkNotNull(gate.openGeneration)
                shot("permission-request")
                back()
                assertFalse(first.get(10, TimeUnit.SECONDS))
                val afterRefusal = shown.localNetwork.action()
                Log.i(TAG, "after a refusal: granted=${permission.granted()} action=$afterRefusal")
                assertTrue(afterRefusal != FeedbackAction.TryAgain)

                // A late result of the first request does not end the second one.
                val second = ask()
                assertTrue(waitFor { gate.openGeneration.let { it != null && it > firstGeneration } })
                gate.onRequestResult(firstGeneration, true)
                Thread.sleep(300)
                assertFalse(second.isDone)

                // Granted while the request is up, then closed: the permission is there.
                val ui = instrumentation.uiAutomation
                ui.grantRuntimePermission(context.packageName, AndroidLocalNetworkPermission.NAME)
                // The system may close its request itself once the permission is there.
                Thread.sleep(1000)
                if (!second.isDone) back()
                val secondAnswer = second.get(10, TimeUnit.SECONDS)
                Log.i(TAG, "granted while asked: answer=$secondAnswer granted=${permission.granted()}")
                assertTrue(permission.granted())
                // The next check asks nothing.
                assertTrue(ask().get(10, TimeUnit.SECONDS))
                assertEquals(FeedbackAction.TryAgain, shown.localNetwork.action())
            } finally {
                gate.endTurn()
                checks.shutdownNow()
            }
        }
    }

    private companion object {
        const val TAG = "LocalNetworkRequest"

        /** The screenshot folder under the app's external files, shared with the popup screenshots. */
        const val SHOTS_DIR = "l2a-shots"
    }
}
