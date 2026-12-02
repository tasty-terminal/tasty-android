package dev.tasty.android.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** The signal hub with a fake source, fake connections and a scheduler on a fake clock, all on the test thread. */
class AppSignalHubTest {
    private class Source : NetworkSignalSource {
        /** Made as [AppSignals] makes its own: a slow collector loses the oldest events. */
        val flow =
            MutableSharedFlow<AppEvent>(
                extraBufferCapacity = AppSignals.BUFFER,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
        override val events = flow

        @Volatile var side = AppSide.NotStarted

        @Volatile var network: AppEvent.NetworkChanged? = null

        override fun current(): AppSide = side

        /** Runs once, right after the next query of the network. */
        @Volatile var afterQuery: (() -> Unit)? = null

        override fun currentNetwork(): AppEvent.NetworkChanged? =
            network.also {
                afterQuery?.let {
                    afterQuery = null
                    it()
                }
            }

        /** A switch as the real source makes it: the side first, then its event. */
        fun switchTo(
            foreground: Boolean,
            send: Boolean = true,
        ) {
            val number = side.transition + 1
            side = AppSide(foreground, number, if (foreground) side.backgroundTransition else number)
            if (send) flow.tryEmit(if (foreground) AppEvent.Foreground(number) else AppEvent.Background(number))
        }

        /** The default network becomes [handle] (null: none). */
        fun network(
            handle: Long?,
            send: Boolean = true,
        ) {
            network = handle?.let { AppEvent.NetworkChanged(it, NetworkKind.Wifi) }
            if (send) flow.tryEmit(network ?: AppEvent.NetworkLost)
        }
    }

    private class Connections(
        val log: MutableList<String>,
    ) : HubConnections {
        var owners: Set<SshOwner> = emptySet()

        /** The owners whose attempts [cancelAll] stops. */
        var stopped: Set<SshOwner> = emptySet()

        /** The owners [beginCleanup] names. */
        var concerned: Set<SshOwner> = emptySet()

        override fun beginCleanup(): Set<SshOwner> {
            log += "beginCleanup"
            return concerned
        }

        override fun cancelAll(reason: StopReason): Set<SshOwner> {
            log += "cancelAll $reason"
            return stopped
        }

        override fun closeAll(reason: CloseReason): Set<SshOwner> {
            log += "closeAll $reason"
            return owners
        }

        override fun endCleanup(nextForeground: Boolean) {
            log += "endCleanup $nextForeground"
        }

        override fun admit() {
            log += "admit"
        }

        override fun signalsMissing(missing: Boolean) {
            log += "signalsMissing $missing"
        }

        /** Runs once, when the hub next tells the owners, before the notice goes out. */
        @Volatile var beforeTelling: (() -> Unit)? = null

        override fun notifyOwners(notice: SshNotice) {
            beforeTelling?.let {
                beforeTelling = null
                it()
            }
            log += "notify $notice"
        }

        override fun notifyEach(
            owners: Set<SshOwner>,
            notice: SshNotice,
        ) {
            for (owner in owners) {
                try {
                    owner.onNotice(notice)
                } catch (_: Exception) {
                    // The others still hear it.
                }
            }
        }
    }

    /** Runs the posted work when asked, and the timers when the fake clock passes them. */
    private class Scheduler : HubScheduler {
        private class Timer(
            val at: Long,
            val task: () -> Unit,
        )

        var now = 0L
        val ready = ConcurrentLinkedDeque<() -> Unit>()
        private val timers = mutableListOf<Timer>()

        /** How many of the next tasks it refuses, as a scheduler that was shut down does. */
        var refuse = 0

        /** How many tasks it took. */
        private var taken = 0

        /** Each runs once, right after the task of its number was taken (the first is 1). */
        val afterTaking = mutableMapOf<Int, () -> Unit>()

        override fun execute(task: () -> Unit) {
            if (refuse > 0) {
                refuse--
                throw RejectedExecutionException("refused for the test")
            }
            ready.addLast(task)
            taken++
            afterTaking.remove(taken)?.invoke()
        }

        override fun schedule(
            delay: Duration,
            task: () -> Unit,
        ): () -> Unit {
            val timer = Timer(now + delay.toNanos(), task)
            timers += timer
            return { timers.remove(timer) }
        }

        fun runReady() {
            while (ready.isNotEmpty()) ready.removeFirst()()
        }

        /** Runs the first [count] tasks ready, in order. */
        fun runFirst(count: Int) {
            repeat(count) { ready.removeFirst()() }
        }

        fun advance(by: Duration) {
            val end = now + by.toNanos()
            while (true) {
                runReady()
                val next = timers.filter { it.at <= end }.minByOrNull { it.at } ?: break
                timers.remove(next)
                now = next.at
                next.task()
            }
            now = end
            runReady()
        }
    }

    // Written from a second thread too, in the tests of a loss while the hub tells the owners.
    private val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val source = Source()
    private val connections = Connections(log)
    private val scheduler = Scheduler()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var startCalls = 0
    private var failStarts = 0
    private var onStart: () -> Unit = { source.switchTo(foreground = true) }

    private val hub =
        AppSignalHub(
            source,
            {
                startCalls++
                if (failStarts > 0) {
                    failStarts--
                    throw IllegalStateException("over the limit of network requests")
                }
                onStart()
                source.network?.handle
            },
            listOf({ event -> log += "broker $event" }, { event -> log += "gate $event" }),
            connections,
            scheduler,
            scope,
            AppSignalHub.GRACE,
            AppSignalHub.SETTLE,
        )

    @After
    fun stopScope() {
        scope.cancel()
    }

    /** Starts on the network [handle] in the foreground and forgets what that logged. */
    private fun started(handle: Long? = 1) {
        source.network(handle, send = false)
        assertTrue(hub.start())
        scheduler.runReady()
        log.clear()
    }

    private val backgroundStage =
        listOf(
            "beginCleanup",
            "broker Background(transition=2)",
            "gate Background(transition=2)",
            "cancelAll Background",
            "closeAll Background",
        )

    @Test
    fun theHubCollectsBeforeStart() {
        // The source sends the replayed foreground inside start; a collector that came later loses it.
        source.network(1, send = false)
        hub.start()
        assertEquals(1, source.flow.subscriptionCount.value)
        // One apply for the event sent inside start, the start network, one apply after start, and
        // the task that takes the attempts again.
        assertEquals(4, scheduler.ready.size)
        scheduler.runReady()
        assertEquals(
            listOf(
                "signalsMissing true",
                "broker Foreground(transition=1)",
                "gate Foreground(transition=1)",
                "admit",
                "signalsMissing false",
                "notify CanReopen(reason=Foreground)",
            ),
            log,
        )
    }

    @Test
    fun aFailedStartIsRetriedOnTheNextStart() {
        failStarts = 1
        assertFalse(hub.start())
        assertEquals(IllegalStateException::class.java.name, hub.startFailure)
        assertEquals(listOf("signalsMissing true", "signalsMissing true"), log)
        scheduler.runReady()
        // Nothing applied: the side is still the one before any switch.
        assertEquals(listOf("signalsMissing true", "signalsMissing true"), log)
        assertTrue(hub.restart())
        assertNull(hub.startFailure)
        assertEquals(2, startCalls)
        // Still one collector.
        assertEquals(1, source.flow.subscriptionCount.value)
        scheduler.runReady()
        assertEquals("signalsMissing true", log[2])
        assertTrue(log.toString(), log.indexOf("signalsMissing false") > 2)
        assertTrue(log.contains("admit"))
        // A restart while the signals run does nothing.
        assertTrue(hub.restart())
        assertEquals(2, startCalls)
    }

    @Test
    fun currentNetworkIsQueriedNotReplayed() {
        started()
        // Two switches whose events were dropped: only the network now counts.
        source.network(2, send = false)
        source.network(3, send = false)
        source.flow.tryEmit(AppEvent.NetworkChanged(2, NetworkKind.Wifi))
        scheduler.runReady()
        assertEquals(listOf("cancelAll NetworkChanged", "closeAll NetworkChanged"), log)
        // A late event of a network already applied changes nothing.
        source.flow.tryEmit(AppEvent.NetworkChanged(3, NetworkKind.Wifi))
        scheduler.runReady()
        assertEquals(2, log.size)
    }

    @Test
    fun theStartNetworkIsNoChange() {
        source.network(7, send = false)
        hub.start()
        scheduler.runReady()
        assertTrue(log.none { it.startsWith("closeAll") || it.contains("Network") })
    }

    @Test
    fun aFirstNetworkAfterNoneIsANewNetwork() {
        started(handle = null)
        source.network(5)
        scheduler.runReady()
        assertEquals(listOf("notify CanReopen(reason=NetworkAppeared)"), log)
        // From then on another network is a change.
        source.network(6)
        scheduler.runReady()
        assertEquals("closeAll NetworkChanged", log.last())
    }

    @Test
    fun backgroundThenForegroundAppliesInOrder() {
        started()
        // The app went to the background and came back before the hub applied either.
        source.switchTo(foreground = false)
        source.switchTo(foreground = true)
        scheduler.runReady()
        assertEquals(
            backgroundStage +
                listOf(
                    "endCleanup true",
                    "broker Foreground(transition=3)",
                    "gate Foreground(transition=3)",
                    "admit",
                    "notify CanReopen(reason=Foreground)",
                ),
            log,
        )
    }

    @Test
    fun aBackgroundStillInTheBackgroundEndsTheKeptAttempts() {
        started()
        source.switchTo(foreground = false)
        scheduler.runReady()
        assertEquals(backgroundStage + "endCleanup false", log)
        // A repeated event of the same switch applies nothing more.
        source.flow.tryEmit(AppEvent.Background(2))
        scheduler.runReady()
        assertEquals(backgroundStage.size + 1, log.size)
    }

    @Test
    fun aFollowerThatThrowsKeepsNeitherTheOtherNorTheStageFromGoingOn() {
        val hub =
            AppSignalHub(
                source,
                {
                    onStart()
                    source.network?.handle
                },
                listOf(
                    { event -> throw IllegalStateException("broker broke on $event") },
                    { event -> log += "gate $event" },
                ),
                connections,
                scheduler,
                scope,
                AppSignalHub.GRACE,
                AppSignalHub.SETTLE,
            )
        source.network(1, send = false)
        assertTrue(hub.start())
        scheduler.runReady()
        log.clear()
        source.switchTo(foreground = false)
        scheduler.runReady()
        assertEquals(backgroundStage.filterNot { it.startsWith("broker ") } + "endCleanup false", log)
        log.clear()
        source.switchTo(foreground = true)
        scheduler.runReady()
        assertEquals(listOf("gate Foreground(transition=3)", "admit", "notify CanReopen(reason=Foreground)"), log)
    }

    @Test
    fun theForegroundIsToldInsideTheLockAStartOrALostApplyWaitsFor() {
        started()
        source.switchTo(foreground = false)
        scheduler.runReady()
        // A lost apply takes the lock the notice is told in, as a start on the main thread does: an
        // owner that waited in the notice for that thread would never get it (SshOwner).
        val waiting =
            Thread {
                scheduler.refuse = 2
                source.switchTo(foreground = false)
            }
        var waitedForTheNotice = false
        connections.beforeTelling = {
            waiting.start()
            waiting.join(300)
            waitedForTheNotice = waiting.isAlive
        }
        source.switchTo(foreground = true)
        scheduler.runReady()
        waiting.join(10_000)
        assertTrue(waitedForTheNotice)
        assertFalse(waiting.isAlive)
    }

    @Test
    fun theOwnersThatHadAHandleHearTheClose() {
        started()
        val heard = mutableListOf<SshNotice>()
        connections.owners = setOf(SshOwner { throw IllegalStateException("a broken owner") }, SshOwner { heard += it })
        source.switchTo(foreground = false)
        scheduler.runReady()
        assertEquals(listOf<SshNotice>(SshNotice.Closed(CloseReason.Background)), heard)
    }

    @Test
    fun moreEventsThanTheBufferApplyTheLatestNetwork() {
        val executor = Executors.newSingleThreadExecutor()
        val slowScope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        try {
            val slow =
                AppSignalHub(
                    source,
                    {
                        onStart()
                        source.network?.handle
                    },
                    emptyList(),
                    connections,
                    scheduler,
                    slowScope,
                    AppSignalHub.GRACE,
                    AppSignalHub.SETTLE,
                )
            source.network(1, send = false)
            assertTrue(slow.start())
            executor.submit {}.get(5, TimeUnit.SECONDS)
            scheduler.runReady()
            log.clear()
            // The collector's thread is busy while twice the buffer of networks come and go.
            val busy = CountDownLatch(1)
            executor.execute { busy.await(5, TimeUnit.SECONDS) }
            repeat(2 * AppSignals.BUFFER) { source.network(it + 2L) }
            busy.countDown()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            // The oldest events were dropped; what was kept still applies the latest network once.
            assertTrue(scheduler.ready.size in 1..AppSignals.BUFFER + 1)
            scheduler.runReady()
            assertEquals(listOf("cancelAll NetworkChanged", "closeAll NetworkChanged"), log)
        } finally {
            slowScope.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun theOwnersOfStoppedAttemptsHearTheCloseToo() {
        started()
        val heard = mutableListOf<SshNotice>()
        val waiting = SshOwner { heard += it }
        connections.stopped = setOf(waiting)
        source.switchTo(foreground = false)
        scheduler.runReady()
        assertEquals(listOf<SshNotice>(SshNotice.Closed(CloseReason.Background)), heard)
        // An owner with a stopped attempt and a closed handle hears it once.
        heard.clear()
        connections.owners = setOf(waiting)
        source.switchTo(foreground = true)
        source.network(2)
        scheduler.runReady()
        assertEquals(listOf<SshNotice>(SshNotice.Closed(CloseReason.NetworkChanged)), heard)
    }

    @Test
    fun aLossFollowedSoonByAChangeIsOneChange() {
        started()
        source.network(null)
        scheduler.runReady()
        assertEquals(listOf("notify NetworkMissing"), log)
        // Cellular came 58 ms after the loss (API 29).
        scheduler.advance(Duration.ofMillis(58))
        source.network(2)
        scheduler.runReady()
        assertEquals(listOf("notify NetworkMissing", "cancelAll NetworkChanged", "closeAll NetworkChanged"), log)
        // The grace ended with the change: nothing more is closed.
        scheduler.advance(Duration.ofSeconds(2))
        assertEquals(3, log.size)
        scheduler.advance(Duration.ofSeconds(3))
        assertEquals("notify CanReopen(reason=NetworkSettled)", log.last())
    }

    @Test
    fun aLossAloneClosesAfterTheGrace() {
        started()
        source.network(null)
        scheduler.runReady()
        scheduler.advance(AppSignalHub.GRACE.minusMillis(1))
        assertEquals(listOf("notify NetworkMissing"), log)
        scheduler.advance(Duration.ofMillis(1))
        assertEquals(listOf("notify NetworkMissing", "cancelAll NetworkLost", "closeAll NetworkLost"), log)
        // The next network is new.
        source.network(4)
        scheduler.runReady()
        assertEquals("notify CanReopen(reason=NetworkAppeared)", log.last())
    }

    @Test
    fun theSameNetworkBackWithinTheGraceClosesNothingAndSaysItReturned() {
        started()
        source.network(null)
        scheduler.runReady()
        source.network(1)
        scheduler.runReady()
        scheduler.advance(Duration.ofSeconds(10))
        assertEquals(listOf("notify NetworkMissing", "notify CanReopen(reason=NetworkReturned)"), log)
        // The same network reported again with no loss says nothing.
        source.network(1)
        scheduler.runReady()
        assertEquals(2, log.size)
    }

    @Test
    fun aSettleWithNoNetworkSaysNothing() {
        started()
        source.network(2)
        scheduler.runReady()
        // The new network is lost just before it settled.
        scheduler.advance(AppSignalHub.SETTLE.minusMillis(500))
        source.network(null)
        scheduler.runReady()
        scheduler.advance(Duration.ofMillis(600))
        assertTrue(log.none { it.contains("NetworkSettled") })
        scheduler.advance(AppSignalHub.GRACE)
        assertEquals(listOf("cancelAll NetworkLost", "closeAll NetworkLost"), log.takeLast(2))
        source.network(3)
        scheduler.runReady()
        assertEquals("notify CanReopen(reason=NetworkAppeared)", log.last())
        assertTrue(log.none { it.contains("NetworkSettled") })
    }

    @Test
    fun twoChangesSettleOnceAfterTheLast() {
        started()
        source.network(2)
        scheduler.runReady()
        // Wi-Fi came 2.968 s after cellular.
        scheduler.advance(Duration.ofMillis(2968))
        source.network(3)
        scheduler.runReady()
        assertEquals(2, log.count { it == "closeAll NetworkChanged" })
        scheduler.advance(AppSignalHub.SETTLE.minusMillis(1))
        assertTrue(log.none { it.contains("NetworkSettled") })
        scheduler.advance(Duration.ofMillis(1))
        assertEquals(1, log.count { it.contains("NetworkSettled") })
    }

    @Test
    fun theSameNetworkBackBeforeItsEventStillSaysItReturnedWhenTheGraceEndsFirst() {
        started()
        source.network(null)
        scheduler.runReady()
        // The source has the network back, but its event has not reached the hub when the grace ends.
        source.network(1, send = false)
        scheduler.advance(AppSignalHub.GRACE)
        assertEquals(listOf("notify NetworkMissing", "notify CanReopen(reason=NetworkReturned)"), log)
        // The late event changes nothing.
        source.flow.tryEmit(AppEvent.NetworkChanged(1, NetworkKind.Wifi))
        scheduler.runReady()
        assertEquals(2, log.size)
    }

    @Test
    fun aSettleWhileAnotherChangeIsOnItsWaySettlesOnlyAfterThatChange() {
        started()
        source.network(2)
        scheduler.runReady()
        scheduler.advance(AppSignalHub.SETTLE.minusMillis(1))
        // The source is on a third network, but its event has not reached the hub when the settle ends.
        source.network(3, send = false)
        scheduler.advance(Duration.ofMillis(1))
        assertTrue(log.none { it.contains("NetworkSettled") })
        assertEquals(2, log.count { it == "closeAll NetworkChanged" })
        scheduler.advance(AppSignalHub.SETTLE)
        assertEquals(1, log.count { it.contains("NetworkSettled") })
    }

    @Test
    fun theOwnersTheCleanupStartNamedHearTheClose() {
        started()
        val heard = mutableListOf<SshNotice>()
        // Its attempt ended on its own before cancelAll, and it has no handle left for closeAll.
        connections.concerned = setOf(SshOwner { heard += it })
        source.switchTo(foreground = false)
        scheduler.runReady()
        assertEquals(listOf<SshNotice>(SshNotice.Closed(CloseReason.Background)), heard)
    }

    @Test
    fun aFirstNetworkRightAfterAStartWithNoneIsNew() {
        source.network(null, send = false)
        assertTrue(hub.start())
        // The network appears after start returned, before the hub ran anything.
        source.network(5, send = false)
        scheduler.runReady()
        assertTrue(log.contains("notify CanReopen(reason=NetworkAppeared)"))
    }

    @Test
    fun aChangeRightAfterTheStartIsAChange() {
        source.network(1, send = false)
        assertTrue(hub.start())
        source.network(2, send = false)
        scheduler.runReady()
        assertTrue(log.contains("closeAll NetworkChanged"))
    }

    @Test
    fun theAppliedNetworkBackRightAfterTheSettleSawAnotherStillSettles() {
        started()
        source.network(2)
        scheduler.runReady()
        scheduler.advance(AppSignalHub.SETTLE.minusMillis(1))
        // When the settle ends the source is on a third network; right after that query it is back
        // on the applied one, and neither switch sent an event.
        source.network(3, send = false)
        source.afterQuery = { source.network(2, send = false) }
        scheduler.advance(Duration.ofMillis(1))
        assertTrue(log.none { it.contains("NetworkSettled") })
        assertEquals(1, log.count { it == "closeAll NetworkChanged" })
        scheduler.advance(AppSignalHub.SETTLE)
        assertEquals(1, log.count { it.contains("NetworkSettled") })
    }

    @Test
    fun theAppliedNetworkBackRightAfterTheSettleSawNoneStillSettles() {
        started()
        source.network(2)
        scheduler.runReady()
        scheduler.advance(AppSignalHub.SETTLE.minusMillis(1))
        // When the settle ends the source has no network for a moment; right after that query it is
        // back on the applied one, and the events of the loss and the return come after the settle.
        source.network(null, send = false)
        source.afterQuery = {
            source.network(2, send = false)
            source.flow.tryEmit(AppEvent.NetworkLost)
            source.flow.tryEmit(AppEvent.NetworkChanged(2, NetworkKind.Wifi))
        }
        scheduler.advance(Duration.ofMillis(1))
        assertTrue(log.none { it.contains("NetworkSettled") })
        assertTrue(log.none { it.contains("NetworkMissing") })
        scheduler.advance(AppSignalHub.SETTLE)
        assertEquals(1, log.count { it == "closeAll NetworkChanged" })
        assertEquals(1, log.count { it.contains("NetworkSettled") })
    }

    @Test
    fun aForegroundAppliedInsideARestartIsToldOnceAfterItSucceeded() {
        failStarts = 1
        assertFalse(hub.start())
        // The restart's start replays the foreground, and the hub applies it before start returns.
        onStart = {
            source.switchTo(foreground = true)
            scheduler.runReady()
        }
        assertTrue(hub.restart())
        scheduler.runReady()
        // Told once, after attempts are taken.
        val taken = log.indexOf("signalsMissing false")
        assertEquals(log.toString(), 1, log.count { it == "notify CanReopen(reason=Foreground)" })
        assertTrue(log.toString(), log.indexOf("notify CanReopen(reason=Foreground)") > taken)
    }

    @Test
    fun theSideTheHubAppliedIsGivenOnItsThread() {
        val seen = mutableListOf<AppEvent>()
        hub.withAppliedSide { seen += it }
        scheduler.runReady()
        // Before any apply: the background the followers start in.
        assertEquals(listOf<AppEvent>(AppEvent.Background(0)), seen)
        started()
        hub.withAppliedSide { seen += it }
        assertEquals(1, seen.size)
        scheduler.runReady()
        assertEquals(AppEvent.Foreground(1), seen.last())
        source.switchTo(foreground = false)
        hub.withAppliedSide { seen += it }
        scheduler.runReady()
        assertEquals(AppEvent.Background(2), seen.last())
    }

    @Test
    fun anEventWhoseApplyWasRefusedLeavesTheCollectorCollecting() {
        source.network(1, send = false)
        // The foreground the start replays is the first task handed to the hub's thread, and the
        // thread refuses it; the start's own tasks are taken.
        onStart = {
            scheduler.refuse = 1
            source.switchTo(foreground = true)
        }
        assertTrue(hub.start())
        scheduler.runReady()
        assertTrue(log.toString(), log.contains("notify CanReopen(reason=Foreground)"))
        // The next switch still reaches the hub and closes the handles.
        source.switchTo(foreground = false)
        scheduler.runReady()
        assertTrue(log.toString(), log.contains("closeAll Background"))
    }

    @Test
    fun aRestartThatFailsAfterItAppliedTheForegroundTellsNothing() {
        failStarts = 1
        assertFalse(hub.start())
        // The restart's start replays the foreground and the hub applies it; then the start
        // network's task is refused, so the restart fails.
        onStart = {
            source.switchTo(foreground = true)
            scheduler.runReady()
            scheduler.refuse = 1
        }
        assertFalse(hub.restart())
        assertTrue(log.toString(), log.contains("admit"))
        // No owner was told to open, and no attempt was taken at any point of the restart.
        assertFalse(log.toString(), log.contains("notify CanReopen(reason=Foreground)"))
        assertFalse(log.toString(), log.contains("signalsMissing false"))
        assertEquals("signalsMissing true", log.last())
    }

    @Test
    fun aStartWhoseFirstTaskIsRefusedIsTriedAgain() {
        source.network(1, send = false)
        // No switch inside start: the first task the hub hands its thread is the start network's.
        onStart = {}
        scheduler.refuse = 1
        assertFalse(hub.start())
        assertEquals("signalsMissing true", log.last())
        assertTrue(hub.restart())
        assertEquals(2, startCalls)
        scheduler.runReady()
        assertTrue(log.toString(), log.contains("signalsMissing false"))
    }

    @Test
    fun aBackgroundWhoseApplyIsRefusedOnceIsStillApplied() {
        started()
        // After the start: the hub's thread refuses the background's apply once, and no other
        // event follows.
        scheduler.refuse = 1
        source.switchTo(foreground = false)
        scheduler.runReady()
        assertEquals(backgroundStage, log.take(backgroundStage.size))
    }

    @Test
    fun anApplyLostAfterTheStartHandedOverItsOwnTakesNoAttempt() {
        source.network(1, send = false)
        // The start hands over the foreground it replays (1), the start network (2) and its apply
        // (3), and the hub's thread runs them. Then, before the start hands over its last task, the
        // apply of a switch to the background is refused twice.
        scheduler.afterTaking[3] = {
            scheduler.runReady()
            scheduler.refuse = 2
            source.switchTo(foreground = false)
        }
        assertTrue(hub.start())
        scheduler.runReady()
        // The background was not applied: no attempt is taken, and no owner is told to open.
        assertFalse(log.toString(), log.contains("signalsMissing false"))
        assertFalse(log.toString(), log.contains("notify CanReopen(reason=Foreground)"))
        assertEquals("signalsMissing true", log.last())
        // The next restart applies it, then takes attempts.
        onStart = {}
        assertTrue(hub.restart())
        scheduler.runReady()
        assertTrue(log.toString(), log.containsAll(backgroundStage))
        assertEquals("signalsMissing false", log.last())
    }

    @Test
    fun theLastTaskOfAnEarlierStartTakesNoAttemptForARestart() {
        source.network(1, send = false)
        // The start hands over the foreground it replays (1), the start network (2), its apply (3)
        // and its last task (4); none of them runs yet.
        assertTrue(hub.start())
        // The apply of a network change is refused twice: the next restart starts again.
        scheduler.refuse = 2
        source.network(2)
        onStart = {}
        // The restart hands over the start network (5) and its apply (6). Then the hub's thread runs
        // the first start's tasks, its last task too, and refuses the restart's last task.
        scheduler.afterTaking[6] = {
            scheduler.runFirst(4)
            scheduler.refuse = 1
        }
        assertFalse(hub.restart())
        // The restart failed: no attempt was taken at any point, and no owner was told to open.
        assertFalse(log.toString(), log.contains("signalsMissing false"))
        assertFalse(log.toString(), log.contains("notify CanReopen(reason=Foreground)"))
        assertEquals("signalsMissing true", log.last())
        // The next restart takes attempts, then tells the held foreground once.
        assertTrue(hub.restart())
        scheduler.runReady()
        val taken = log.indexOf("signalsMissing false")
        assertEquals(log.toString(), 1, log.count { it == "notify CanReopen(reason=Foreground)" })
        assertTrue(log.toString(), taken in 0 until log.indexOf("notify CanReopen(reason=Foreground)"))
    }

    /**
     * When the hub next tells the owners, another thread loses the apply of a switch to the
     * background (both handovers refused), and the notice waits up to a second for it.
     */
    private fun loseAnApplyWhileTelling(): Thread {
        val losing =
            Thread {
                scheduler.refuse = 2
                source.switchTo(foreground = false)
            }
        connections.beforeTelling = {
            losing.start()
            losing.join(1000)
        }
        return losing
    }

    /** The foreground was told once, before the loss stopped taking attempts again. */
    private fun assertToldBeforeTheLoss(losing: Thread) {
        losing.join(10_000)
        assertFalse(losing.isAlive)
        val told = log.indexOf("notify CanReopen(reason=Foreground)")
        assertEquals(log.toString(), 1, log.count { it == "notify CanReopen(reason=Foreground)" })
        assertTrue(log.toString(), told in 0 until log.lastIndexOf("signalsMissing true"))
    }

    @Test
    fun anApplyLostWhileTheStartTellsTheHeldForegroundComesAfterTheNotice() {
        source.network(1, send = false)
        val losing = loseAnApplyWhileTelling()
        assertTrue(hub.start())
        scheduler.runReady()
        assertToldBeforeTheLoss(losing)
    }

    @Test
    fun anApplyLostWhileTheForegroundIsToldComesAfterTheNotice() {
        started()
        source.switchTo(foreground = false)
        scheduler.runReady()
        val losing = loseAnApplyWhileTelling()
        source.switchTo(foreground = true)
        scheduler.runReady()
        assertToldBeforeTheLoss(losing)
    }

    @Test
    fun aBackgroundWhoseApplyIsLostTakesNoAttemptUntilARestart() {
        started()
        scheduler.refuse = 2
        source.switchTo(foreground = false)
        // The apply was refused twice: no attempt is taken, as the side could not be applied.
        assertEquals(listOf("signalsMissing true"), log)
        onStart = {}
        assertTrue(hub.restart())
        assertEquals(2, startCalls)
        scheduler.runReady()
        assertTrue(log.toString(), log.containsAll(backgroundStage))
        assertEquals("signalsMissing false", log.last())
    }
}
