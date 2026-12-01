package dev.tasty.android.net

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.AppNet
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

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
        assertSame(entry.net, AppNet.of(context).events?.net)
    }
}
