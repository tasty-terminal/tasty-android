package dev.tasty.android.net.remote

import dev.tasty.android.net.AppEvent
import dev.tasty.android.net.NetworkKind
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** How the repository follows the app going to the background and coming back. */
class RemoteTastyOverviewSignalsTest {
    private val harness = OverviewHarness()

    // What the query for the side of the app answers.
    private val foreground = AtomicBoolean(true)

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
        inForeground: Boolean = true,
        io: CoroutineDispatcher = harness.io,
    ): RemoteTastyOverview {
        foreground.set(inForeground)
        return RemoteTastyOverview(
            events = harness.events,
            inForeground = { foreground.get() },
            source = source,
            scope = harness.scope,
            interpreter = FakeInterpreter(),
            io = io,
            onAppDefect = { harness.defects += it },
        )
    }

    /** Sends [event]; a lifecycle event also moves the side the query answers. */
    private fun send(event: AppEvent) {
        when (event) {
            is AppEvent.Background -> foreground.set(false)
            is AppEvent.Foreground -> foreground.set(true)
            else -> Unit
        }
        check(harness.events.tryEmit(event))
    }

    private var switches = 0L

    /** The next switch to the foreground, numbered as the app signals number it. */
    private fun nextForeground() = AppEvent.Foreground(++switches)

    /** The next switch to the background, numbered as the app signals number it. */
    private fun nextBackground() = AppEvent.Background(++switches)

    @Test
    fun anAnswerThatComesBackAfterGoingToTheBackgroundIsDropped() {
        val repo = repository()
        val held = HeldAnswer(CallResult.Ok(R3_REPLY))
        val channel = FakeChannel { held.answer() }
        repo.connect(channel)
        held.awaitEntered()

        send(nextBackground())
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
        send(nextBackground())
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
        send(nextBackground())
        harness.settle()

        val release = harness.hold()
        send(nextForeground())
        send(nextBackground())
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

        send(nextBackground())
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

        send(nextBackground())
        send(nextForeground())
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
        send(nextForeground())
        harness.settle()
        assertEquals(0, source.asked.get())

        send(nextBackground())
        send(nextForeground())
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
        send(nextBackground())
        val given = FakeChannel()
        repo.connect(given)
        harness.settle()
        assertEquals(0, given.calls.size)
        assertEquals(1, given.finishes.get())
        assertEquals(OverviewState.Closed(ClosedCause.InBackground), repo.state.value)

        send(nextForeground())
        harness.settle()
        assertEquals(1, reopened.calls.size)
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun theStartingSideComesFromTheQuery() {
        // Rule 2: no event says the app is in the background, the query does.
        val repo = repository(inForeground = false)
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

        send(nextForeground())
        harness.settle()

        assertEquals(2, channel.calls.size)
        assertEquals(0, source.asked.get())
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun aForegroundWithNothingToReopenAsksNothing() {
        val source = Reopener()
        val repo = repository(source)
        send(nextBackground())
        send(nextForeground())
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

        send(nextBackground())
        send(nextForeground())
        check(entered.await(5, TimeUnit.SECONDS))
        send(nextBackground())
        released.countDown()
        harness.settle()

        assertEquals(0, reopened.calls.size)
        assertEquals(1, reopened.finishes.get())
        assertEquals(OverviewState.Closed(ClosedCause.InBackground), repo.state.value)
    }

    /** Sends [events] as a late collector takes them: when the app is already back in front. */
    private fun sendLate(vararg events: AppEvent) {
        check(foreground.get())
        for (event in events) check(harness.events.tryEmit(event))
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
        sendLate(nextBackground(), nextForeground())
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
        sendLate(nextBackground())
        harness.settle()
        assertEquals(1, reopened.calls.size)
        sendLate(nextForeground())
        harness.settle()
        assertEquals(1, source.asked.get())
        assertEquals(1, reopened.calls.size)

        // A later foreground signal while the app stays in front reads again.
        sendLate(nextForeground())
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
        sendLate(nextBackground(), nextForeground())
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

        send(nextBackground())
        send(nextForeground())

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
        foreground.set(false)
        send(AppEvent.NetworkLost)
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
        send(nextBackground())
        harness.settle()

        foreground.set(true)
        send(AppEvent.NetworkChanged(handle = 2, kind = NetworkKind.Cellular))
        harness.settle()

        assertEquals(1, source.asked.get())
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun aSourceThatThrowsIsTakenAsNothingToReopen() {
        val repo = repository(source = { throw IllegalStateException("no profile") })
        repo.connect(FakeChannel())
        harness.settle()

        send(nextBackground())
        send(nextForeground())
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

        send(AppEvent.NetworkChanged(handle = 1, kind = NetworkKind.Wifi))
        send(AppEvent.NetworkLost)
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

        send(nextBackground())
        send(nextForeground())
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

        send(nextBackground())
        send(nextBackground())
        repo.close()
        harness.settle()

        assertEquals(1, channel.finishes.get())
    }
}
