package dev.tasty.android.net

import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.AppNet
import dev.tasty.android.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/** The network objects of the app process and the app's entry. */
@RunWith(AndroidJUnit4::class)
class AppNetTest {
    @Test
    fun theAppEntryAlwaysHasTheGateAndTheBroker() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val net = AppNet.of(context)
        // Whichever caller opens the app's entry first (the device identity here, or an earlier
        // test in this process), the entry has the process's broker and local network gate.
        val identity = runBlocking { DeviceIdentity.forApp(context) }
        val entry = runBlocking { NetworkEntry.forApp(context) }
        assertEquals(entry.net.deviceId(), identity.deviceId())
        assertSame(net.prompts, entry.prompts)
        assertSame(net.gate, entry.localNetworkCheck)
        assertSame(net, AppNet.of(context))
    }

    @Test
    fun theSignalsAreTheProcessOnesAndReadOnly() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val signals = AppNet.of(context).signals
        assertSame(signals, AppNet.of(context).signals)
        // Not the signals themselves: a reader cannot start or stop them.
        assertFalse(signals is AppSignals)
    }

    @Test
    fun theAppEntryHasThePumpOfTheProcess() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val entry = runBlocking { NetworkEntry.forApp(context) }
        // The pump of the process reads the app's entry, not one of its own.
        val events = checkNotNull(AppNet.of(context).events)
        assertSame(entry.net, events.net)
        // And it runs: it read the lists at least once.
        assertTrue(waitFor { events.snapshots >= 1 })
    }

    @Test
    fun theReadOnlySignalsAreTheOnesTheHubStarted() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val signals = AppNet.of(context).signals
        // Only the hub starts signals in this process: signals that nobody started see no switch.
        // The process is sent to the background first, so the foreground after it is a new switch
        // whatever side the test began on.
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertTrue(waitFor { signals.current().foreground })
            val inFront = signals.current()
            scenario.moveToState(Lifecycle.State.CREATED)
            assertTrue(waitFor { signals.current().backgroundTransition > inFront.transition })
            val behind = signals.current()
            scenario.moveToState(Lifecycle.State.RESUMED)
            assertTrue(waitFor { signals.current().foreground && signals.current().transition > behind.transition })
        }
    }

    private fun waitFor(condition: () -> Boolean): Boolean {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            if (System.nanoTime() > end) return false
            Thread.sleep(50)
        }
        return true
    }
}
