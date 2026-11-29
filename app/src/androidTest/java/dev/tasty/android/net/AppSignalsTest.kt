package dev.tasty.android.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Runs the app signals against a test lifecycle and the emulator's real default network. */
@RunWith(AndroidJUnit4::class)
class AppSignalsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val scope = CoroutineScope(Dispatchers.Default + Job())
    private val started = mutableListOf<AppSignals>()

    /** Passes the calls on to the real ConnectivityManager and keeps what was registered. */
    private class RecordingSource(
        private val real: DefaultNetworkSource,
    ) : DefaultNetworkSource {
        val registered = mutableListOf<ConnectivityManager.NetworkCallback>()
        val unregistered = mutableListOf<ConnectivityManager.NetworkCallback>()

        override fun register(callback: ConnectivityManager.NetworkCallback) {
            real.register(callback)
            registered += callback
        }

        override fun unregister(callback: ConnectivityManager.NetworkCallback) {
            unregistered += callback
            real.unregister(callback)
        }
    }

    /** A source with no network, for the lifecycle checks. */
    private object NoNetworks : DefaultNetworkSource {
        override fun register(callback: ConnectivityManager.NetworkCallback) = Unit

        override fun unregister(callback: ConnectivityManager.NetworkCallback) = Unit
    }

    /** Fails the first registration, as the system does over its request limit, then passes on. */
    private class FailingOnceSource(
        private val real: DefaultNetworkSource,
    ) : DefaultNetworkSource {
        val attempts = mutableListOf<ConnectivityManager.NetworkCallback>()
        val unregistered = mutableListOf<ConnectivityManager.NetworkCallback>()

        override fun register(callback: ConnectivityManager.NetworkCallback) {
            attempts += callback
            if (attempts.size == 1) throw IllegalStateException("refused for the test")
            real.register(callback)
        }

        override fun unregister(callback: ConnectivityManager.NetworkCallback) {
            unregistered += callback
            real.unregister(callback)
        }
    }

    @After
    fun stopAll() {
        instrumentation.runOnMainSync { started.forEach { it.stop() } }
        scope.cancel()
    }

    private fun collect(signals: AppSignals): LinkedBlockingQueue<AppEvent> {
        val queue = LinkedBlockingQueue<AppEvent>()
        val subscribed = CountDownLatch(1)
        scope.launch { signals.events.onSubscription { subscribed.countDown() }.collect { queue.put(it) } }
        check(subscribed.await(5, TimeUnit.SECONDS)) { "the collector did not subscribe" }
        return queue
    }

    private fun start(signals: AppSignals) {
        started += signals
        instrumentation.runOnMainSync { signals.start() }
    }

    private fun stop(signals: AppSignals) = instrumentation.runOnMainSync { signals.stop() }

    /**
     * The handle of the default network as the system's own default network callback reports it.
     * `activeNetwork` is not used: on the API 37 emulator it returned null to this app (which has
     * no INTERNET permission yet) while the default network callback reported the network.
     */
    private fun systemDefaultNetwork(): Long {
        val handles = LinkedBlockingQueue<Long>()
        val reference =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = handles.put(network.networkHandle)

                override fun onBlockedStatusChanged(
                    network: Network,
                    blocked: Boolean,
                ) {
                    Log.i(TAG, "reference network ${network.networkHandle} blocked=$blocked")
                }
            }
        connectivity.registerDefaultNetworkCallback(reference)
        try {
            val handle = handles.poll(10, TimeUnit.SECONDS)
            Log.i(TAG, "reference network $handle activeNetwork=${connectivity.activeNetwork?.networkHandle}")
            return checkNotNull(handle) { "the emulator has no default network" }
        } finally {
            connectivity.unregisterNetworkCallback(reference)
        }
    }

    private fun LinkedBlockingQueue<AppEvent>.next(): AppEvent? = poll(10, TimeUnit.SECONDS)

    private fun LinkedBlockingQueue<AppEvent>.none(): AppEvent? = poll(500, TimeUnit.MILLISECONDS)

    @Test
    fun startAndStopOfTheLifecycleAreForegroundAndBackground() {
        val owner = TestLifecycleOwner(Lifecycle.State.CREATED)
        val signals = AppSignals(owner.lifecycle, NoNetworks)
        val events = collect(signals)
        start(signals)
        assertNull(events.none())

        owner.currentState = Lifecycle.State.STARTED
        assertEquals(AppEvent.Foreground, events.next())
        owner.currentState = Lifecycle.State.CREATED
        assertEquals(AppEvent.Background, events.next())
        owner.currentState = Lifecycle.State.RESUMED
        assertEquals(AppEvent.Foreground, events.next())
        owner.currentState = Lifecycle.State.CREATED
        assertEquals(AppEvent.Background, events.next())

        stop(signals)
        owner.currentState = Lifecycle.State.STARTED
        assertNull(events.none())
    }

    @Test
    fun startingInTheForegroundSendsForegroundAtOnce() {
        val owner = TestLifecycleOwner(Lifecycle.State.STARTED)
        val signals = AppSignals(owner.lifecycle, NoNetworks)
        val events = collect(signals)
        start(signals)
        assertEquals(AppEvent.Foreground, events.next())
        assertNull(events.none())
    }

    @Test
    fun theCurrentNetworkComesFirstAndStopReleasesTheCallback() {
        val active = systemDefaultNetwork()
        val source = RecordingSource(ConnectivityDefaultNetworkSource(connectivity))
        val owner = TestLifecycleOwner(Lifecycle.State.CREATED)
        val signals = AppSignals(owner.lifecycle, source)
        val events = collect(signals)

        start(signals)
        start(signals)
        assertEquals(1, source.registered.size)
        val first = events.next()
        assertTrue("first event $first", first is AppEvent.NetworkChanged)
        first as AppEvent.NetworkChanged
        assertEquals(active, first.handle)
        Log.i(TAG, "first network handle=${first.handle} kind=${first.kind}")

        stop(signals)
        stop(signals)
        assertEquals(listOf(source.registered.single()), source.unregistered)

        // A new start reports the network again.
        start(signals)
        assertEquals(2, source.registered.size)
        assertEquals(first, events.next())
        stop(signals)
        assertEquals(source.registered, source.unregistered)

        // The system takes a limited number of network requests from one app (100 in the Android
        // sources), so more rounds than that fail when stop leaves enough callbacks registered to
        // reach the limit. A few leaked callbacks would still pass. Asking the system whether one
        // callback is still registered gives different answers on different Android versions.
        // The system counts a release only later, so a quick round can meet the limit for a
        // moment: start then throws, and is tried again until LIMIT_WAIT_MS has passed. Leaked
        // callbacks are never counted out, so a leak still fails.
        var retries = 0
        repeat(ROUNDS) {
            retries += startWaitingForTheLimit(signals)
            stop(signals)
        }
        Log.i(TAG, "rounds=$ROUNDS retries over the request limit=$retries")
        assertEquals(2 + ROUNDS, source.registered.size)
        assertEquals(source.registered, source.unregistered)
    }

    /** Starts [signals], trying again while the system refuses the registration; returns the retries. */
    private fun startWaitingForTheLimit(signals: AppSignals): Int {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LIMIT_WAIT_MS)
        var retries = 0
        while (true) {
            var thrown: Throwable? = null
            instrumentation.runOnMainSync { thrown = runCatching { signals.start() }.exceptionOrNull() }
            val error = thrown ?: return retries
            // The system's exception for the limit is not in the public SDK, so it is told by name.
            if (error.javaClass.simpleName != "TooManyRequestsException" || System.nanoTime() > deadline) throw error
            retries++
            Thread.sleep(20)
        }
    }

    @Test
    fun aFailedRegistrationLeavesTheSignalsStopped() {
        val source = FailingOnceSource(ConnectivityDefaultNetworkSource(connectivity))
        val owner = TestLifecycleOwner(Lifecycle.State.CREATED)
        val signals = AppSignals(owner.lifecycle, source)
        val events = collect(signals)
        started += signals

        var thrown: Throwable? = null
        instrumentation.runOnMainSync { thrown = runCatching { signals.start() }.exceptionOrNull() }
        assertTrue("start threw $thrown", thrown is IllegalStateException)
        // Not started: the lifecycle has no observer and stop has nothing to release.
        owner.currentState = Lifecycle.State.STARTED
        assertNull(events.none())
        stop(signals)
        assertEquals(emptyList<ConnectivityManager.NetworkCallback>(), source.unregistered)

        // The next start registers again and reports.
        start(signals)
        assertEquals(2, source.attempts.size)
        // The lifecycle is already started, so Foreground comes too; the order of the two can vary.
        val seen = listOf(events.next(), events.next())
        assertTrue("events $seen", AppEvent.Foreground in seen)
        assertEquals(systemDefaultNetwork(), seen.filterIsInstance<AppEvent.NetworkChanged>().single().handle)
        stop(signals)
        assertEquals(listOf(source.attempts[1]), source.unregistered)
    }

    @Test
    fun forAppReportsTheCurrentNetwork() {
        val signals = AppSignals.forApp(context)
        val events = collect(signals)
        start(signals)
        val seen = mutableListOf<AppEvent>()
        while (seen.none { it is AppEvent.NetworkChanged }) {
            seen += events.next() ?: break
        }
        Log.i(TAG, "forApp events=$seen")
        val network = seen.filterIsInstance<AppEvent.NetworkChanged>().singleOrNull()
        assertEquals(systemDefaultNetwork(), network?.handle)
        stop(signals)
    }

    private companion object {
        const val TAG = "AppSignalsTest"
        const val ROUNDS = 150
        const val LIMIT_WAIT_MS = 5_000L
    }
}
