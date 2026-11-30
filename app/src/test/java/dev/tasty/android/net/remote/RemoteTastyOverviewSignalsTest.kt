package dev.tasty.android.net.remote

import dev.tasty.android.net.AppEvent
import dev.tasty.android.net.NetworkKind
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** How the repository follows the app going to the background and coming back. */
class RemoteTastyOverviewSignalsTest {
    private val harness = OverviewHarness()
    private val signals = harness.signals

    @After
    fun tearDown() = harness.close()

    /** Gives out the channels in [channels] in turn, then null. */
    private class Reopener(
        vararg channels: OverviewChannel,
    ) : OverviewChannelSource {
        private val left = ArrayDeque(channels.toList())
        val asked = AtomicInteger()

        override fun reopen(): OverviewChannel? {
            asked.incrementAndGet()
            return synchronized(left) { left.removeFirstOrNull() }
        }
    }

    private fun repository(
        source: OverviewChannelSource = Reopener(),
        signals: FakeSignals = this.signals,
        io: CoroutineDispatcher = harness.io,
        scope: CoroutineScope = harness.scope,
    ): RemoteTastyOverview =
        RemoteTastyOverview(
            signals = signals,
            source = source,
            scope = scope,
            interpreter = FakeInterpreter(),
            io = io,
            onAppDefect = { harness.defects += it },
        )

    @Test
    fun anAnswerThatComesBackAfterGoingToTheBackgroundIsDropped() {
        val repo = repository()
        val held = HeldAnswer(CallResult.Ok(R3_REPLY))
        val channel = FakeChannel { held.answer() }
        repo.connect(channel)
        held.awaitEntered()

        signals.send(foreground = false)
        held.release()
        harness.settle()

        assertEquals(OverviewState.Closed(ClosedCause.InBackground), repo.state.value)
        assertEquals(1, channel.finishes.get())
    }

    @Test
    fun aRefreshQueuedBeforeGoingBackSendsNothing() {
        val repo = repository()
        val channel = FakeChannel()
        repo.connect(channel)
        harness.settle()

        val release = harness.hold()
        repo.refresh()
        signals.send(foreground = false)
        release()
        harness.settle()

        assertEquals(1, channel.calls.size)
        assertEquals(1, channel.finishes.get())
        assertEquals(OverviewState.Closed(ClosedCause.InBackground), repo.state.value)
    }

    @Test
    fun aReopenQueuedBeforeGoingBackIsNotStarted() {
        val source = Reopener(FakeChannel())
        val repo = repository(source)
        repo.connect(FakeChannel())
        harness.settle()
        signals.send(foreground = false)
        harness.settle()

        val release = harness.hold()
        signals.send(foreground = true)
        signals.send(foreground = false)
        release()
        harness.settle()

        assertEquals(0, source.asked.get())
        assertEquals(OverviewState.Closed(ClosedCause.InBackground), repo.state.value)
    }

    @Test
    fun aRefreshInTheBackgroundSendsNothing() {
        val repo = repository()
        val channel = FakeChannel()
        repo.connect(channel)
        harness.settle()

        signals.send(foreground = false)
        repo.refresh()
        harness.settle()

        assertEquals(1, channel.calls.size)
        assertEquals(1, channel.finishes.get())
        assertEquals(OverviewState.Closed(ClosedCause.InBackground), repo.state.value)
    }

    @Test
    fun theForegroundReadsThroughANewChannel() {
        val reopened = FakeChannel()
        val source = Reopener(reopened)
        val repo = repository(source)
        val first = FakeChannel()
        repo.connect(first)
        harness.settle()

        signals.send(foreground = false)
        signals.send(foreground = true)
        harness.settle()

        assertEquals(1, source.asked.get())
        assertEquals(1, reopened.calls.size)
        assertEquals(0, reopened.finishes.get())
        assertEquals(1, first.finishes.get())
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun aRemoteWhoseChannelEndedIsReopenedAfterTheBackground() {
        val reopened = FakeChannel()
        val source = Reopener(reopened)
        val repo = repository(source)
        val ended = FakeChannel.failing(ChannelFailure.Closed)
        repo.connect(ended)
        harness.settle()
        assertEquals(OverviewState.Closed(ClosedCause.ChannelEnded), repo.state.value)

        // In front, nothing opens it again on its own.
        signals.send(foreground = true)
        harness.settle()
        assertEquals(0, source.asked.get())

        signals.send(foreground = false)
        signals.send(foreground = true)
        harness.settle()
        assertEquals(1, source.asked.get())
        assertEquals(1, reopened.calls.size)
        assertEquals(1, ended.finishes.get())
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun signalsSentBeforeTheChannelAreFollowed() {
        val reopened = FakeChannel()
        val source = Reopener(reopened)
        val repo = repository(source)

        // Rule 1: the repository collects from the constructor on.
        signals.send(foreground = false)
        val given = FakeChannel()
        repo.connect(given)
        harness.settle()
        assertEquals(0, given.calls.size)
        assertEquals(1, given.finishes.get())
        assertEquals(OverviewState.Closed(ClosedCause.InBackground), repo.state.value)

        signals.send(foreground = true)
        harness.settle()
        assertEquals(1, reopened.calls.size)
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun theStartingSideComesFromTheQuery() {
        // Rule 2: no event says the app is in the background, the query does.
        val repo = repository(signals = FakeSignals(foreground = false))
        val given = FakeChannel()
        repo.connect(given)
        harness.settle()
        assertEquals(0, given.calls.size)
        assertEquals(1, given.finishes.get())
        assertEquals(OverviewState.Closed(ClosedCause.InBackground), repo.state.value)
    }

    @Test
    fun aForegroundWithTheChannelStillThereReadsAgain() {
        val source = Reopener()
        val repo = repository(source)
        val channel = FakeChannel()
        repo.connect(channel)
        harness.settle()

        signals.send(foreground = true)
        harness.settle()

        assertEquals(2, channel.calls.size)
        assertEquals(0, source.asked.get())
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun aForegroundWithNothingToReopenAsksNothing() {
        val source = Reopener()
        val repo = repository(source)
        signals.send(foreground = false)
        signals.send(foreground = true)
        harness.settle()
        assertEquals(0, source.asked.get())
        assertEquals(OverviewState.Idle, repo.state.value)
    }

    @Test
    fun aChannelReopenedAfterGoingBackIsEndedUnused() {
        val reopened = FakeChannel()
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val source =
            OverviewChannelSource {
                entered.countDown()
                check(released.await(5, TimeUnit.SECONDS))
                reopened
            }
        val repo = repository(source)
        repo.connect(FakeChannel())
        harness.settle()

        signals.send(foreground = false)
        signals.send(foreground = true)
        check(entered.await(5, TimeUnit.SECONDS))
        signals.send(foreground = false)
        released.countDown()
        harness.settle()

        assertEquals(0, reopened.calls.size)
        assertEquals(1, reopened.finishes.get())
        assertEquals(OverviewState.Closed(ClosedCause.InBackground), repo.state.value)
    }

    /** Switches to [sides] in turn, then delivers their events, as a collector that is late takes them. */
    private fun sendLate(vararg sides: Boolean) {
        val events = sides.map(signals::switchTo)
        signals.deliver(*events.toTypedArray())
    }

    @Test
    fun aBackgroundTakenLateWithTheForegroundStillEndsAndReopens() {
        val reopened = FakeChannel()
        val source = Reopener(reopened)
        val repo = repository(source)
        val first = FakeChannel()
        repo.connect(first)
        harness.settle()

        // Both signals are taken before the reopen runs.
        val release = harness.hold()
        sendLate(false, true)
        assertEquals(0, source.asked.get())
        release()
        harness.settle()

        assertEquals(1, first.finishes.get())
        assertEquals(1, source.asked.get())
        assertEquals(1, reopened.calls.size)
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun aForegroundTakenAfterTheReturnWasReadReadsNothingMore() {
        val reopened = FakeChannel()
        val source = Reopener(reopened)
        val repo = repository(source)
        repo.connect(FakeChannel())
        harness.settle()

        // The reopen and its read finish before the foreground signal of the same return is taken.
        val back = signals.switchTo(foreground = false)
        val front = signals.switchTo(foreground = true)
        signals.deliver(back)
        harness.settle()
        assertEquals(1, reopened.calls.size)
        signals.deliver(front)
        harness.settle()
        assertEquals(1, source.asked.get())
        assertEquals(1, reopened.calls.size)

        // A later foreground signal while the app stays in front reads again.
        signals.send(foreground = true)
        harness.settle()
        assertEquals(2, reopened.calls.size)
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun aBackgroundTakenLateAfterTheChannelEndedReopens() {
        val reopened = FakeChannel()
        val source = Reopener(reopened)
        val repo = repository(source)
        repo.connect(FakeChannel.failing(ChannelFailure.Closed))
        harness.settle()
        assertEquals(OverviewState.Closed(ClosedCause.ChannelEnded), repo.state.value)

        // Both signals are taken before the reopen runs.
        val release = harness.hold()
        sendLate(false, true)
        assertEquals(0, source.asked.get())
        release()
        harness.settle()

        assertEquals(1, source.asked.get())
        assertEquals(1, reopened.calls.size)
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun anImmediateDispatcherReopensAfterTheChangeIsPublished() {
        val reopened = FakeChannel()
        lateinit var repo: RemoteTastyOverview
        val seen = CopyOnWriteArrayList<OverviewState>()
        val source =
            OverviewChannelSource {
                seen += repo.state.value
                reopened
            }
        repo = repository(source, io = Dispatchers.Unconfined)
        repo.connect(FakeChannel())
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)

        signals.send(foreground = false)
        signals.send(foreground = true)

        assertEquals(listOf<OverviewState>(OverviewState.Closed(ClosedCause.InBackground)), seen)
        assertEquals(1, reopened.calls.size)
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun aLostBackgroundIsMadeUpByTheNextSignal() {
        val repo = repository()
        val channel = FakeChannel()
        repo.connect(channel)
        harness.settle()

        // The background event was dropped; the next signal asks the query.
        signals.switchTo(foreground = false)
        signals.deliver(AppEvent.NetworkLost)
        harness.settle()

        assertEquals(1, channel.finishes.get())
        assertEquals(OverviewState.Closed(ClosedCause.InBackground), repo.state.value)
    }

    @Test
    fun aLostForegroundIsMadeUpByTheNextSignal() {
        val reopened = FakeChannel()
        val source = Reopener(reopened)
        val repo = repository(source)
        repo.connect(FakeChannel())
        harness.settle()
        signals.send(foreground = false)
        harness.settle()

        signals.switchTo(foreground = true)
        signals.deliver(AppEvent.NetworkChanged(handle = 2, kind = NetworkKind.Cellular))
        harness.settle()

        assertEquals(1, source.asked.get())
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun aSourceThatThrowsIsTakenAsNothingToReopen() {
        val repo = repository(source = { throw IllegalStateException("no profile") })
        repo.connect(FakeChannel())
        harness.settle()

        signals.send(foreground = false)
        signals.send(foreground = true)
        harness.settle()

        assertEquals(OverviewState.Closed(ClosedCause.InBackground), repo.state.value)
        assertEquals(1, harness.defects.size)
        // The source's text stays out of the record.
        assertTrue(harness.defects.none { "no profile" in it })
    }

    @Test
    fun networkSignalsLeaveTheChannelAlone() {
        val repo = repository()
        val channel = FakeChannel()
        repo.connect(channel)
        harness.settle()

        signals.deliver(AppEvent.NetworkChanged(handle = 1, kind = NetworkKind.Wifi))
        signals.deliver(AppEvent.NetworkLost)
        harness.settle()

        assertEquals(1, channel.calls.size)
        assertEquals(0, channel.finishes.get())
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun closingStopsFollowingTheSignals() {
        val source = Reopener(FakeChannel())
        val repo = repository(source)
        val channel = FakeChannel()
        repo.connect(channel)
        harness.settle()
        repo.close()

        signals.send(foreground = false)
        signals.send(foreground = true)
        harness.settle()

        assertEquals(0, source.asked.get())
        assertEquals(1, channel.finishes.get())
        assertEquals(OverviewState.Closed(ClosedCause.RepositoryClosed), repo.state.value)
    }

    @Test
    fun theBackgroundFinishesTheChannelOnce() {
        val repo = repository()
        val channel = FakeChannel()
        repo.connect(channel)
        harness.settle()

        signals.send(foreground = false)
        signals.send(foreground = false)
        repo.close()
        harness.settle()

        assertEquals(1, channel.finishes.get())
    }

    @Test
    fun eachReturnReadsThroughANewChannelWhenItsSignalsWereLost() {
        val first = FakeChannel()
        val second = FakeChannel()
        val third = FakeChannel()
        val source = Reopener(second, third)
        val repo = repository(source)
        repo.connect(first)
        harness.settle()
        signals.send(foreground = false)
        harness.settle()

        // The first return is taken from the query at a network signal; its own event is lost.
        signals.switchTo(foreground = true)
        signals.deliver(AppEvent.NetworkChanged(handle = 2, kind = NetworkKind.Cellular))
        harness.settle()
        assertEquals(1, source.asked.get())
        assertEquals(1, second.calls.size)

        // The background after it is lost too; only the next return's event comes.
        signals.switchTo(foreground = false)
        signals.send(foreground = true)
        harness.settle()

        assertEquals(2, source.asked.get())
        assertEquals(1, third.calls.size)
        assertEquals(1, second.finishes.get())
        assertEquals(1, first.finishes.get())
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun switchEventsTakenAfterTheQueryHadThemOpenNothingMore() {
        val reopened = FakeChannel()
        val source = Reopener(reopened, FakeChannel())
        val repo = repository(source)
        val first = FakeChannel()
        repo.connect(first)
        harness.settle()

        // Network signals are taken first, in the background and then back in front.
        val back = signals.switchTo(foreground = false)
        signals.deliver(AppEvent.NetworkLost)
        harness.settle()
        val front = signals.switchTo(foreground = true)
        signals.deliver(AppEvent.NetworkChanged(handle = 2, kind = NetworkKind.Cellular))
        harness.settle()
        assertEquals(1, reopened.calls.size)

        // The two switch events come after the return was read.
        signals.deliver(back, front)
        harness.settle()

        assertEquals(1, source.asked.get())
        assertEquals(1, reopened.calls.size)
        assertEquals(0, reopened.finishes.get())
        assertEquals(1, first.finishes.get())
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun catchingUpWithSwitchesThatEndInTheBackgroundOnlyEndsTheChannel() {
        val source = Reopener(FakeChannel())
        val repo = repository(source)
        val first = FakeChannel()
        repo.connect(first)
        harness.settle()

        val old = signals.switchTo(foreground = false)
        signals.switchTo(foreground = true)
        signals.switchTo(foreground = false)
        signals.deliver(old)
        harness.settle()

        assertEquals(1, first.finishes.get())
        assertEquals(0, source.asked.get())
        assertEquals(OverviewState.Closed(ClosedCause.InBackground), repo.state.value)
    }

    @Test
    fun catchingUpWithSwitchesThatEndInFrontReopensOnce() {
        val reopened = FakeChannel()
        val source = Reopener(reopened, FakeChannel())
        val repo = repository(source)
        val first = FakeChannel()
        repo.connect(first)
        harness.settle()

        val old = signals.switchTo(foreground = false)
        val rest =
            listOf(
                signals.switchTo(foreground = true),
                signals.switchTo(foreground = false),
                signals.switchTo(foreground = true),
            )
        signals.deliver(old)
        harness.settle()
        assertEquals(1, first.finishes.get())
        assertEquals(1, source.asked.get())
        assertEquals(1, reopened.calls.size)

        signals.deliver(*rest.toTypedArray())
        harness.settle()
        assertEquals(1, source.asked.get())
        assertEquals(1, reopened.calls.size)
        assertEquals(0, reopened.finishes.get())
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun aReturnTakenWithItsBackgroundAndNothingReopenedStaysInTheBackground() {
        val source = Reopener()
        val repo = repository(source)
        val first = FakeChannel()
        repo.connect(first)
        harness.settle()

        sendLate(false, true)
        harness.settle()

        assertEquals(1, source.asked.get())
        assertEquals(1, first.finishes.get())
        assertEquals(OverviewState.Closed(ClosedCause.InBackground), repo.state.value)
    }

    @Test
    fun aReturnTakenWithItsBackgroundKeepsTheEndOfTheChannel() {
        val source = Reopener()
        val repo = repository(source)
        repo.connect(FakeChannel.failing(ChannelFailure.Closed))
        harness.settle()
        assertEquals(OverviewState.Closed(ClosedCause.ChannelEnded), repo.state.value)

        sendLate(false, true)
        harness.settle()

        assertEquals(1, source.asked.get())
        assertEquals(OverviewState.Closed(ClosedCause.ChannelEnded), repo.state.value)
    }

    /**
     * Runs [test] with a repository whose signals are collected on a thread of their own, so a
     * state collector resumes inside the repository's change, not after it as it would on the
     * unconfined scope; [test] gets a function that waits until the signals delivered so far were
     * followed.
     */
    private fun onOwnThread(test: (scope: CoroutineScope, followed: () -> Unit) -> Unit) {
        val thread: ExecutorService = Executors.newSingleThreadExecutor()
        val scope = CoroutineScope(SupervisorJob() + thread.asCoroutineDispatcher())
        try {
            test(scope) { thread.submit {}.get(5, TimeUnit.SECONDS) }
        } finally {
            scope.cancel()
            thread.shutdownNow()
        }
    }

    @Test
    fun aChannelGivenWhileAReturnTakenWithItsBackgroundPublishesWins() =
        onOwnThread { scope, followed ->
            val source = Reopener(FakeChannel())
            val repo = repository(source, scope = scope)
            val first = FakeChannel()
            repo.connect(first)
            harness.settle()
            val second = FakeChannel()
            val given = AtomicBoolean()
            val inside = AtomicBoolean()
            harness.scope.launch {
                repo.state.collect {
                    val closing = it == OverviewState.Closed(ClosedCause.InBackground)
                    if (closing && given.compareAndSet(false, true)) {
                        inside.set(Thread.holdsLock(repo.lock))
                        repo.connect(second)
                    }
                }
            }

            sendLate(false, true)
            followed()
            harness.settle()

            assertTrue(given.get())
            assertTrue(inside.get())
            assertEquals(1, first.finishes.get())
            assertEquals(0, source.asked.get())
            assertEquals(1, second.calls.size)
            assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
        }

    @Test
    fun closingWhileAReturnTakenWithItsBackgroundPublishesOpensNothing() =
        onOwnThread { scope, followed ->
            val source = Reopener(FakeChannel())
            val repo = repository(source, scope = scope)
            val first = FakeChannel()
            repo.connect(first)
            harness.settle()
            val inside = AtomicBoolean()
            harness.scope.launch {
                repo.state.collect {
                    if (it == OverviewState.Closed(ClosedCause.InBackground)) {
                        inside.set(Thread.holdsLock(repo.lock))
                        repo.close()
                    }
                }
            }

            sendLate(false, true)
            followed()
            harness.settle()

            assertTrue(inside.get())
            assertEquals(1, first.finishes.get())
            assertEquals(0, source.asked.get())
            assertEquals(OverviewState.Closed(ClosedCause.RepositoryClosed), repo.state.value)
        }

    @Test
    fun replayedStartsInFrontReadOnceThroughTheSameChannel() {
        val source = Reopener(FakeChannel())
        val repo = repository(source)
        val channel = FakeChannel()
        repo.connect(channel)
        harness.settle()

        val replays = listOf(signals.switchTo(foreground = true), signals.switchTo(foreground = true))
        signals.deliver(replays.first())
        harness.settle()
        assertEquals(2, channel.calls.size)

        signals.deliver(replays.last())
        harness.settle()
        assertEquals(2, channel.calls.size)
        assertEquals(0, channel.finishes.get())
        assertEquals(0, source.asked.get())
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    /** Holds its first reopen until [release], then gives [late]; later reopens give [latest]. */
    private class SlowFirstReopen(
        private val late: OverviewChannel,
        private val latest: OverviewChannel,
    ) : OverviewChannelSource {
        val asked = AtomicInteger()
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)

        override fun reopen(): OverviewChannel? {
            if (asked.incrementAndGet() > 1) return latest
            entered.countDown()
            check(released.await(5, TimeUnit.SECONDS)) { "the test did not release the reopen" }
            return late
        }

        fun awaitEntered() = check(entered.await(5, TimeUnit.SECONDS)) { "the reopen did not start" }

        fun release() = released.countDown()
    }

    /**
     * Starts a reopen and holds it, then lets one signal take in another background and return,
     * with [onState] collecting the states from then on.
     */
    private fun catchUpWhileReopening(
        source: SlowFirstReopen,
        onState: (RemoteTastyOverview, OverviewState) -> Unit = { _, _ -> },
    ): RemoteTastyOverview {
        val repo = repository(source)
        repo.connect(FakeChannel())
        harness.settle()
        signals.send(foreground = false)
        signals.send(foreground = true)
        source.awaitEntered()
        harness.scope.launch { repo.state.collect { onState(repo, it) } }

        sendLate(false, true)
        source.release()
        harness.settle()
        return repo
    }

    @Test
    fun aReturnTakenWithItsBackgroundDropsTheReopenStillRunning() {
        val late = FakeChannel()
        val latest = FakeChannel()
        val source = SlowFirstReopen(late, latest)
        val repo = catchUpWhileReopening(source)

        assertEquals(0, late.calls.size)
        assertEquals(1, late.finishes.get())
        assertEquals(2, source.asked.get())
        assertEquals(1, latest.calls.size)
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun closingOnTheLoadingOfTheLatestReopenEndsBothChannels() {
        val late = FakeChannel()
        val latest = FakeChannel()
        val source = SlowFirstReopen(late, latest)
        val inside = AtomicBoolean()
        val repo =
            catchUpWhileReopening(source) { repo, state ->
                if (state == OverviewState.Loading) {
                    inside.set(Thread.holdsLock(repo.lock))
                    repo.close()
                }
            }

        assertTrue(inside.get())
        assertEquals(0, late.calls.size)
        assertEquals(1, late.finishes.get())
        assertEquals(0, latest.calls.size)
        assertEquals(1, latest.finishes.get())
        assertEquals(OverviewState.Closed(ClosedCause.RepositoryClosed), repo.state.value)
    }

    @Test
    fun aChannelGivenOnTheLoadingOfTheLatestReopenWins() {
        val late = FakeChannel()
        val latest = FakeChannel()
        val second = FakeChannel()
        val given = AtomicBoolean()
        val inside = AtomicBoolean()
        val source = SlowFirstReopen(late, latest)
        val repo =
            catchUpWhileReopening(source) { repo, state ->
                if (state == OverviewState.Loading && given.compareAndSet(false, true)) {
                    inside.set(Thread.holdsLock(repo.lock))
                    repo.connect(second)
                }
            }

        assertTrue(inside.get())
        assertEquals(0, late.calls.size)
        assertEquals(1, late.finishes.get())
        assertEquals(0, latest.calls.size)
        assertEquals(1, latest.finishes.get())
        assertEquals(1, second.calls.size)
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun aSignalFollowedDuringTheFirstQueryIsNotUndone() {
        val signals = FakeSignals(foreground = false)
        // The first query has read the background when the app comes to the front, and that
        // signal is followed before the query returns.
        signals.onQuery = { signals.send(foreground = true) }
        val repo = repository(signals = signals)
        val channel = FakeChannel()
        repo.connect(channel)
        harness.settle()

        assertEquals(1, channel.calls.size)
        assertEquals(0, channel.finishes.get())
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }
}
