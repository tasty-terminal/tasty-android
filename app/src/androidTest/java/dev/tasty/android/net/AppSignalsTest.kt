package dev.tasty.android.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleObserver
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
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

        override fun current(): AppEvent.NetworkChanged? = real.current()
    }

    /** A source with no network, for the lifecycle checks. */
    private object NoNetworks : DefaultNetworkSource {
        override fun register(callback: ConnectivityManager.NetworkCallback) = Unit

        override fun unregister(callback: ConnectivityManager.NetworkCallback) = Unit

        override fun current(): AppEvent.NetworkChanged? = null
    }

    /**
     * Keeps the callbacks it is given without registering them, so only the test calls them, and
     * answers [now] as the current network, as the system does before the first callback came.
     */
    private class HeldSource(
        private val now: AppEvent.NetworkChanged? = null,
    ) : DefaultNetworkSource {
        val registered = mutableListOf<ConnectivityManager.NetworkCallback>()

        override fun register(callback: ConnectivityManager.NetworkCallback) {
            registered += callback
        }

        override fun unregister(callback: ConnectivityManager.NetworkCallback) = Unit

        override fun current(): AppEvent.NetworkChanged? = now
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

        override fun current(): AppEvent.NetworkChanged? = real.current()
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
     * The handle of the default network as the system's own default network callback reports it: a
     * reference that does not go through the code under test, which reads `activeNetwork` at start.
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
        assertEquals(AppSide.NotStarted, signals.current())
        val events = collect(signals)
        start(signals)
        assertNull(events.none())
        assertEquals(AppSide(foreground = false, transition = 0, backgroundTransition = 0), signals.current())

        owner.currentState = Lifecycle.State.STARTED
        assertEquals(AppEvent.Foreground(1), events.next())
        assertEquals(AppSide(foreground = true, transition = 1, backgroundTransition = 0), signals.current())
        owner.currentState = Lifecycle.State.CREATED
        assertEquals(AppEvent.Background(2), events.next())
        assertEquals(AppSide(foreground = false, transition = 2, backgroundTransition = 2), signals.current())
        owner.currentState = Lifecycle.State.RESUMED
        assertEquals(AppEvent.Foreground(3), events.next())
        assertEquals(AppSide(foreground = true, transition = 3, backgroundTransition = 2), signals.current())
        owner.currentState = Lifecycle.State.CREATED
        assertEquals(AppEvent.Background(4), events.next())
        assertEquals(AppSide(foreground = false, transition = 4, backgroundTransition = 4), signals.current())

        stop(signals)
        owner.currentState = Lifecycle.State.STARTED
        assertNull(events.none())
        assertEquals(AppSide(foreground = false, transition = 4, backgroundTransition = 4), signals.current())
    }

    @Test
    fun theQueryIsNeverOlderThanAnEvent() {
        val owner = TestLifecycleOwner(Lifecycle.State.CREATED)
        val signals = AppSignals(owner.lifecycle, NoNetworks)
        val events = collect(signals)
        start(signals)

        // All three switches happen before any event is looked at.
        owner.currentState = Lifecycle.State.STARTED
        owner.currentState = Lifecycle.State.CREATED
        owner.currentState = Lifecycle.State.STARTED
        val seen = listOf(events.next(), events.next(), events.next())
        assertEquals(listOf(AppEvent.Foreground(1), AppEvent.Background(2), AppEvent.Foreground(3)), seen)
        for (event in seen) {
            val number = (event as? AppEvent.Foreground)?.transition ?: (event as AppEvent.Background).transition
            assertTrue("$event against ${signals.current()}", signals.current().transition >= number)
        }
        assertEquals(AppSide(foreground = true, transition = 3, backgroundTransition = 2), signals.current())
        assertNull(events.none())
    }

    /**
     * Reads the query where each switch event is taken, in a collector that the event wakes at once
     * on the thread that sends it: the side of the switch is already there.
     */
    @Test
    fun theQueryWhereAnEventIsTakenHasItsSwitch() {
        val owner = TestLifecycleOwner(Lifecycle.State.CREATED)
        val signals = AppSignals(owner.lifecycle, NoNetworks)
        val taken = LinkedBlockingQueue<Pair<AppEvent, AppSide>>()
        val subscribed = CountDownLatch(1)
        val collector = CoroutineScope(Dispatchers.Unconfined + Job())
        collector.launch {
            signals.events.onSubscription { subscribed.countDown() }.collect { taken.put(it to signals.current()) }
        }
        check(subscribed.await(5, TimeUnit.SECONDS)) { "the collector did not subscribe" }
        try {
            start(signals)
            owner.currentState = Lifecycle.State.STARTED
            taken.expect(AppEvent.Foreground(1))
            owner.currentState = Lifecycle.State.CREATED
            taken.expect(AppEvent.Background(2))
            owner.currentState = Lifecycle.State.RESUMED
            taken.expect(AppEvent.Foreground(3))
            // A replayed start, then the background a restart makes up.
            stop(signals)
            start(signals)
            taken.expect(AppEvent.Foreground(4))
            stop(signals)
            owner.currentState = Lifecycle.State.CREATED
            start(signals)
            taken.expect(AppEvent.Background(5))
            assertNull(taken.poll(500, TimeUnit.MILLISECONDS))
        } finally {
            collector.cancel()
        }
    }

    /** Takes the next event with the query read where it was taken, and checks both. */
    private fun LinkedBlockingQueue<Pair<AppEvent, AppSide>>.expect(event: AppEvent) {
        val (got, side) = checkNotNull(poll(10, TimeUnit.SECONDS)) { "no event, expected $event" }
        assertEquals(event, got)
        val number = (event as? AppEvent.Foreground)?.transition ?: (event as AppEvent.Background).transition
        assertTrue("$side where $event was taken", side.transition >= number)
        assertEquals("$side where $event was taken", event is AppEvent.Foreground, side.foreground)
    }

    @Test
    fun aNetworkSignalLeavesANumberedSideAlone() {
        val (network, capabilities) = systemDefaultReport()
        val source = HeldSource()
        val owner = TestLifecycleOwner(Lifecycle.State.CREATED)
        val signals = AppSignals(owner.lifecycle, source)
        val events = collect(signals)
        start(signals)
        owner.currentState = Lifecycle.State.STARTED
        assertEquals(AppEvent.Foreground(1), events.next())
        owner.currentState = Lifecycle.State.CREATED
        assertEquals(AppEvent.Background(2), events.next())
        val side = AppSide(foreground = false, transition = 2, backgroundTransition = 2)
        assertEquals(side, signals.current())

        // The test reports a default network and then loses it, through the callback the signals gave.
        val callback = source.registered.single()
        callback.onCapabilitiesChanged(network, capabilities)
        val changed = events.next()
        assertTrue("event $changed", changed is AppEvent.NetworkChanged)
        assertEquals(network.networkHandle, (changed as AppEvent.NetworkChanged).handle)
        assertEquals(side, signals.current())
        assertEquals(changed, signals.currentNetwork())
        callback.onLost(network)
        assertEquals(AppEvent.NetworkLost, events.next())
        assertEquals(side, signals.current())
        assertNull(signals.currentNetwork())
        assertNull(events.none())
    }

    /** The default network and its capabilities as the system's own default network callback reports them. */
    private fun systemDefaultReport(): Pair<Network, NetworkCapabilities> {
        val reports = LinkedBlockingQueue<Pair<Network, NetworkCapabilities>>()
        val reference =
            object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(
                    network: Network,
                    capabilities: NetworkCapabilities,
                ) = reports.put(network to capabilities)
            }
        connectivity.registerDefaultNetworkCallback(reference)
        try {
            return checkNotNull(reports.poll(10, TimeUnit.SECONDS)) { "the emulator has no default network" }
        } finally {
            connectivity.unregisterNetworkCallback(reference)
        }
    }

    @Test
    fun repeatedStartAndStopKeepTheNumbers() {
        val owner = TestLifecycleOwner(Lifecycle.State.CREATED)
        val signals = AppSignals(owner.lifecycle, NoNetworks)
        val events = collect(signals)
        start(signals)
        owner.currentState = Lifecycle.State.STARTED
        owner.currentState = Lifecycle.State.CREATED
        owner.currentState = Lifecycle.State.STARTED
        assertEquals(AppEvent.Foreground(3), listOf(events.next(), events.next(), events.next()).last())
        val side = AppSide(foreground = true, transition = 3, backgroundTransition = 2)
        assertEquals(side, signals.current())

        start(signals)
        assertNull(events.none())
        assertEquals(side, signals.current())
        stop(signals)
        stop(signals)
        assertNull(events.none())
        assertEquals(side, signals.current())
    }

    @Test
    fun restartingInTheForegroundTakesANewForegroundNumberOnly() {
        val owner = TestLifecycleOwner(Lifecycle.State.CREATED)
        val signals = AppSignals(owner.lifecycle, NoNetworks)
        val events = collect(signals)
        start(signals)
        owner.currentState = Lifecycle.State.STARTED
        owner.currentState = Lifecycle.State.CREATED
        owner.currentState = Lifecycle.State.STARTED
        assertEquals(AppEvent.Foreground(3), listOf(events.next(), events.next(), events.next()).last())

        // Stopped in front; the app goes back and comes to the front again unseen.
        stop(signals)
        owner.currentState = Lifecycle.State.CREATED
        owner.currentState = Lifecycle.State.STARTED
        start(signals)
        assertEquals(AppEvent.Foreground(4), events.next())
        assertNull(events.none())
        assertEquals(AppSide(foreground = true, transition = 4, backgroundTransition = 2), signals.current())
    }

    @Test
    fun restartingInTheBackgroundAfterStoppingInFrontSendsTheMissedBackground() {
        val owner = TestLifecycleOwner(Lifecycle.State.CREATED)
        val signals = AppSignals(owner.lifecycle, NoNetworks)
        val events = collect(signals)
        start(signals)
        owner.currentState = Lifecycle.State.STARTED
        assertEquals(AppEvent.Foreground(1), events.next())

        // Stopped in front; the app goes back unseen.
        stop(signals)
        owner.currentState = Lifecycle.State.CREATED
        start(signals)
        assertEquals(AppEvent.Background(2), events.next())
        assertNull(events.none())
        assertEquals(AppSide(foreground = false, transition = 2, backgroundTransition = 2), signals.current())

        // Started again in the background: nothing more to make up.
        stop(signals)
        start(signals)
        assertNull(events.none())
        owner.currentState = Lifecycle.State.STARTED
        assertEquals(AppEvent.Foreground(3), events.next())
    }

    /**
     * When the replayed `ON_START` comes compared with [AppSignals.start] returning, on the main
     * thread: first start, then a start after stop. The values are logged for the record.
     */
    @Test
    fun theReplayOfAStartOutsideALifecycleCallback() {
        val owner = TestLifecycleOwner(Lifecycle.State.STARTED)
        val signals = AppSignals(owner.lifecycle, NoNetworks)
        val events = collect(signals)
        started += signals

        var first: AppSide? = null
        instrumentation.runOnMainSync {
            signals.start()
            first = signals.current()
        }
        Log.i(TAG, "replay right after the first start returned: $first")
        assertEquals(AppSide(foreground = true, transition = 1, backgroundTransition = 0), first)
        assertEquals(AppEvent.Foreground(1), events.next())

        stop(signals)
        var again: AppSide? = null
        instrumentation.runOnMainSync {
            signals.start()
            again = signals.current()
        }
        Log.i(TAG, "replay right after the start after stop returned: $again")
        assertEquals(AppSide(foreground = true, transition = 2, backgroundTransition = 0), again)
        assertEquals(AppEvent.Foreground(2), events.next())
        assertNull(events.none())
    }

    /**
     * When the replayed `ON_START` comes if [AppSignals.start] is called while the lifecycle is
     * sending `ON_START` to another observer. The values are logged for the record.
     */
    @Test
    fun theReplayOfAStartInsideALifecycleCallback() {
        val owner = TestLifecycleOwner(Lifecycle.State.CREATED)
        val signals = AppSignals(owner.lifecycle, NoNetworks)
        val events = collect(signals)
        started += signals

        var inside: AppSide? = null
        val starter =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_START) {
                    signals.start()
                    inside = signals.current()
                }
            }
        instrumentation.runOnMainSync { owner.lifecycle.addObserver(starter) }
        owner.currentState = Lifecycle.State.STARTED
        var after: AppSide? = null
        instrumentation.runOnMainSync { after = signals.current() }
        Log.i(TAG, "replay inside a callback: right after start returned $inside, after the dispatch $after")

        assertEquals(AppEvent.Foreground(1), events.next())
        assertNull(events.none())
        assertEquals(AppSide(foreground = true, transition = 1, backgroundTransition = 0), after)
        instrumentation.runOnMainSync { owner.lifecycle.removeObserver(starter) }
    }

    @Test
    fun startingInTheForegroundSendsForegroundAtOnce() {
        val owner = TestLifecycleOwner(Lifecycle.State.STARTED)
        val signals = AppSignals(owner.lifecycle, NoNetworks)
        val events = collect(signals)
        start(signals)
        assertEquals(AppEvent.Foreground(1), events.next())
        assertNull(events.none())
        assertEquals(AppSide(foreground = true, transition = 1, backgroundTransition = 0), signals.current())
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
        // A network signal is not a switch.
        assertEquals(AppSide.NotStarted, signals.current())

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
        // A quick round can meet the limit for a moment (seen on API 29; the likely reason, not
        // confirmed, is that the system counts a release only some time after it): start then
        // throws, and is tried again until LIMIT_WAIT_MS has passed. Leaked callbacks are never
        // counted out, so a leak still fails.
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
        assertTrue("events $seen", seen.any { it is AppEvent.Foreground })
        assertEquals(systemDefaultNetwork(), seen.filterIsInstance<AppEvent.NetworkChanged>().single().handle)
        stop(signals)
        assertEquals(listOf(source.attempts[1]), source.unregistered)
    }

    /** A lifecycle that refuses every observer, as the real one does off the main thread. */
    private class RefusingLifecycle : Lifecycle() {
        override val currentState: State = State.CREATED

        override fun addObserver(observer: LifecycleObserver): Unit =
            throw IllegalStateException("refused for the test")

        override fun removeObserver(observer: LifecycleObserver) = Unit
    }

    /**
     * Refuses the first release before it releases anything, then passes the calls on. It
     * registers a stand-in for each callback that passes the system's calls on to it and records
     * which callback a system call reached.
     */
    private class FailingFirstReleaseSource(
        private val real: DefaultNetworkSource,
        private var refusals: Int = 1,
    ) : DefaultNetworkSource {
        val attempts = mutableListOf<ConnectivityManager.NetworkCallback>()
        val released = mutableListOf<ConnectivityManager.NetworkCallback>()
        val reached = LinkedBlockingQueue<ConnectivityManager.NetworkCallback>()
        private val standIns = HashMap<ConnectivityManager.NetworkCallback, ConnectivityManager.NetworkCallback>()

        override fun register(callback: ConnectivityManager.NetworkCallback) {
            val standIn =
                object : ConnectivityManager.NetworkCallback() {
                    override fun onCapabilitiesChanged(
                        network: Network,
                        capabilities: NetworkCapabilities,
                    ) {
                        reached.put(callback)
                        callback.onCapabilitiesChanged(network, capabilities)
                    }

                    override fun onLost(network: Network) {
                        reached.put(callback)
                        callback.onLost(network)
                    }
                }
            real.register(standIn)
            standIns[callback] = standIn
            attempts += callback
        }

        override fun unregister(callback: ConnectivityManager.NetworkCallback) {
            if (refusals > 0) {
                refusals--
                throw IllegalStateException("release refused for the test")
            }
            real.unregister(checkNotNull(standIns[callback]))
            released += callback
        }

        override fun current(): AppEvent.NetworkChanged? = real.current()
    }

    /** Refuses the first observer, then passes the calls on to [real]. */
    private class RefusingOnceLifecycle(
        private val real: Lifecycle,
    ) : Lifecycle() {
        private var refused = false

        override val currentState: State get() = real.currentState

        override fun addObserver(observer: LifecycleObserver) {
            if (!refused) {
                refused = true
                throw IllegalStateException("refused for the test")
            }
            real.addObserver(observer)
        }

        override fun removeObserver(observer: LifecycleObserver) = real.removeObserver(observer)
    }

    @Test
    fun aReleaseThatFailedBeforeReleasingIsDoneOnTheNextStart() {
        val source = FailingFirstReleaseSource(ConnectivityDefaultNetworkSource(connectivity))
        val owner = TestLifecycleOwner(Lifecycle.State.CREATED)
        val signals = AppSignals(RefusingOnceLifecycle(owner.lifecycle), source)
        val events = collect(signals)
        started += signals
        var thrown: Throwable? = null
        instrumentation.runOnMainSync { thrown = runCatching { signals.start() }.exceptionOrNull() }
        assertEquals("refused for the test", thrown?.message)
        assertEquals(listOf("release refused for the test"), thrown!!.suppressed.map { it.message })
        assertTrue(source.released.isEmpty())

        // The next start first releases the callback that is still registered.
        start(signals)
        assertEquals(listOf(source.attempts[0]), source.released)
        assertEquals(2, source.attempts.size)
        val first = events.next()
        assertTrue("first event $first", first is AppEvent.NetworkChanged)
        assertEquals(systemDefaultNetwork(), (first as AppEvent.NetworkChanged).handle)
        // The system calls the new callback after the start; the released one may have had calls before.
        var reached: ConnectivityManager.NetworkCallback?
        do {
            reached = source.reached.poll(10, TimeUnit.SECONDS)
        } while (reached != null && reached !== source.attempts[1])
        assertSame(source.attempts[1], reached)
        // A call of the released one sends nothing; a call of the new one sends its change, and it
        // is the next event, so the released one sent nothing before it.
        val (network, capabilities) = systemDefaultReport()
        source.attempts[0].onLost(network)
        source.attempts[1].onCapabilitiesChanged(Network.fromNetworkHandle(OTHER_NETWORK), capabilities)
        assertEquals(OTHER_NETWORK, (events.next() as? AppEvent.NetworkChanged)?.handle)
        stop(signals)
        assertEquals(source.attempts, source.released)
    }

    @Test
    fun aReleaseOfACallbackNeverRegisteredIsAnIllegalArgument() {
        // The port's contract the next start relies on: only a callback the system does not have
        // gives IllegalArgumentException.
        val source = ConnectivityDefaultNetworkSource(connectivity)
        val never = object : ConnectivityManager.NetworkCallback() {}
        assertThrows(IllegalArgumentException::class.java) { source.unregister(never) }
    }

    @Test
    fun aLeftoverWhoseReleaseFailsAgainIsKeptForTheStartAfter() {
        val source = FailingFirstReleaseSource(ConnectivityDefaultNetworkSource(connectivity), refusals = 2)
        val owner = TestLifecycleOwner(Lifecycle.State.CREATED)
        val signals = AppSignals(RefusingOnceLifecycle(owner.lifecycle), source)
        started += signals
        var thrown: Throwable? = null
        instrumentation.runOnMainSync { thrown = runCatching { signals.start() }.exceptionOrNull() }
        assertEquals("refused for the test", thrown?.message)
        // The release of the leftover fails again: the start fails and registers nothing new.
        instrumentation.runOnMainSync { thrown = runCatching { signals.start() }.exceptionOrNull() }
        assertEquals("release refused for the test", thrown?.message)
        assertEquals(1, source.attempts.size)
        assertTrue(source.released.isEmpty())
        // The start after that releases it, then starts.
        start(signals)
        assertEquals(listOf(source.attempts[0]), source.released)
        assertEquals(2, source.attempts.size)
        stop(signals)
        assertEquals(source.attempts, source.released)
    }

    /** Releases on the real ConnectivityManager, then throws the first time. */
    private class FailingReleaseSource(
        private val real: DefaultNetworkSource,
    ) : DefaultNetworkSource {
        val attempts = mutableListOf<ConnectivityManager.NetworkCallback>()
        val unregistered = mutableListOf<ConnectivityManager.NetworkCallback>()
        private var refused = false

        override fun register(callback: ConnectivityManager.NetworkCallback) {
            real.register(callback)
            attempts += callback
        }

        override fun unregister(callback: ConnectivityManager.NetworkCallback) {
            unregistered += callback
            real.unregister(callback)
            if (!refused) {
                refused = true
                throw IllegalStateException("release refused for the test")
            }
        }

        override fun current(): AppEvent.NetworkChanged? = real.current()
    }

    @Test
    fun aRefusedObserverWithAFailedReleaseLeavesTheSignalsStopped() {
        val source = FailingReleaseSource(ConnectivityDefaultNetworkSource(connectivity))
        val signals = AppSignals(RefusingLifecycle(), source)

        var thrown: Throwable? = null
        instrumentation.runOnMainSync { thrown = runCatching { signals.start() }.exceptionOrNull() }
        assertEquals("refused for the test", thrown?.message)
        assertEquals(listOf("release refused for the test"), thrown!!.suppressed.map { it.message })
        assertEquals(source.attempts, source.unregistered)
        assertNull(signals.currentNetwork())

        // Stopped: stop releases nothing, and the next start registers again. It first tries the
        // release that threw again; the system no longer has that callback, and that try passes
        // (on API 37 it returns; an IllegalArgumentException would count as released too).
        stop(signals)
        assertEquals(1, source.unregistered.size)
        instrumentation.runOnMainSync { thrown = runCatching { signals.start() }.exceptionOrNull() }
        assertEquals("refused for the test", thrown?.message)
        assertEquals(2, source.attempts.size)
        assertEquals(listOf(source.attempts[0], source.attempts[0], source.attempts[1]), source.unregistered)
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
        // The query gives the network of the latest event; stop forgets it.
        assertEquals(network, signals.currentNetwork())
        stop(signals)
        assertNull(signals.currentNetwork())
    }

    @Test
    fun theStartNetworkIsKnownBeforeItsFirstCallback() {
        val now = AppEvent.NetworkChanged(42, NetworkKind.Wifi)
        val signals = AppSignals(TestLifecycleOwner(Lifecycle.State.CREATED).lifecycle, HeldSource(now))
        val events = collect(signals)
        start(signals)
        // No callback came, and the query already has the network the system reports as the default.
        assertEquals(now, signals.currentNetwork())
        assertEquals(now, events.next())
        stop(signals)
        assertNull(signals.currentNetwork())

        // The real source answers the system's default network.
        val real = ConnectivityDefaultNetworkSource(connectivity).current()
        Log.i(TAG, "current network handle=${real?.handle} kind=${real?.kind}")
        assertEquals(systemDefaultNetwork(), real?.handle)
    }

    private companion object {
        const val TAG = "AppSignalsTest"

        /** A network handle the emulator does not have: net id 4242 in the form `Network.getNetworkHandle` gives. */
        const val OTHER_NETWORK = 18222656966669L
        const val ROUNDS = 150
        const val LIMIT_WAIT_MS = 5_000L
    }
}
