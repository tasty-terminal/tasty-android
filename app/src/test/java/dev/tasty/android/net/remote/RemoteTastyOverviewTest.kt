package dev.tasty.android.net.remote

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** The outcome of each answer of a fake channel, read through fake readers. */
class RemoteTastyOverviewTest {
    private val harness = OverviewHarness()
    private val interpreter = FakeInterpreter()

    @After
    fun tearDown() = harness.close()

    private fun repository(
        requiredCapabilities: Set<String> = emptySet(),
        io: CoroutineDispatcher = harness.io,
        source: OverviewChannelSource = OverviewChannelSource { null },
    ): RemoteTastyOverview =
        RemoteTastyOverview(
            // In the foreground, and nothing switches.
            signals = harness.signals,
            source = source,
            scope = harness.scope,
            interpreter = interpreter,
            io = io,
            requiredCapabilities = requiredCapabilities,
            onAppDefect = { harness.defects += it },
        )

    /** The state after [channel] was given to a new repository and its read came back. */
    private fun stateAfterReading(channel: FakeChannel): OverviewState {
        val repo = repository()
        repo.connect(channel)
        harness.settle()
        return repo.state.value
    }

    private fun failingWith(failure: ChannelFailure) = stateAfterReading(FakeChannel.failing(failure))

    @Test
    fun aPeerWithoutRequestsIsNotCalled() {
        val channel = FakeChannel(caps = setOf("net.other"))
        assertEquals(OverviewState.RequestsNotOffered, stateAfterReading(channel))
        assertEquals(0, channel.calls.size)
    }

    @Test
    fun theReplyIsListedAsItCame() {
        val channel = FakeChannel()
        assertEquals(OverviewState.Listed(R3_OVERVIEW), stateAfterReading(channel))
        assertEquals(
            listOf(FakeChannel.Call("workspace.overview", "{}", RemoteTastyOverview.CALL_TIMEOUT)),
            channel.calls,
        )
        assertEquals(listOf(R3_REPLY), interpreter.parsed)
    }

    @Test
    fun theStateIsLoadingUntilTheFirstReadComesBack() {
        val repo = repository()
        assertEquals(OverviewState.Idle, repo.state.value)
        val held = HeldAnswer(CallResult.Ok(R3_REPLY))
        repo.connect(FakeChannel { held.answer() })
        held.awaitEntered()
        assertEquals(OverviewState.Loading, repo.state.value)
        held.release()
        harness.settle()
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun aMissingMethodIsUnsupported() {
        assertEquals(OverviewState.Unsupported, failingWith(ChannelFailure.Remote(FakeInterpreter.NOT_FOUND)))
    }

    @Test
    fun aStringCodeIsAnOrdinaryRemoteError() {
        assertEquals(
            OverviewState.RemoteError(code = "\"-32601\"", message = null),
            failingWith(ChannelFailure.Remote(FakeInterpreter.STRING_CODE)),
        )
    }

    @Test
    fun aFractionalCodeIsAnOrdinaryRemoteError() {
        assertEquals(
            OverviewState.RemoteError(code = "-32601.0", message = null),
            failingWith(ChannelFailure.Remote(FakeInterpreter.FLOAT_CODE)),
        )
    }

    @Test
    fun aMalformedErrorObjectIsMalformed() {
        assertEquals(
            OverviewState.Malformed(MalformedPart.ErrorObject),
            failingWith(ChannelFailure.Remote("[1]")),
        )
    }

    @Test
    fun aResponseTooLargeIsNotAnEmptyList() {
        assertEquals(OverviewState.ResponseTooLarge, failingWith(ChannelFailure.ResponseTooLarge))
    }

    @Test
    fun aTimeoutKeepsTheChannel() {
        val repo = repository()
        val channel =
            FakeChannel { index ->
                if (index == 0) CallResult.Failed(ChannelFailure.TimedOut) else CallResult.Ok(R3_REPLY)
            }
        repo.connect(channel)
        harness.settle()
        assertEquals(OverviewState.TimedOut, repo.state.value)
        assertEquals(0, channel.finishes.get())

        repo.refresh()
        harness.settle()
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
        assertEquals(2, channel.calls.size)
    }

    @Test
    fun invalidParamsAreAnAppDefect() {
        assertEquals(OverviewState.InvalidParams, failingWith(ChannelFailure.InvalidParams("expected value")))
        assertEquals(1, harness.defects.size)
        // The library's detail text stays out of the record.
        assertTrue(harness.defects.none { "expected value" in it })
    }

    @Test
    fun aMissingDomainCapabilityIsNotUnsupported() {
        val repo = repository(requiredCapabilities = setOf("attach", "workspace.overview"))
        repo.connect(FakeChannel())
        harness.settle()
        assertEquals(OverviewState.MissingCapabilities(setOf("attach"), R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun anArrayReplyIsMalformed() {
        val channel = FakeChannel { CallResult.Ok(ARRAY_REPLY) }
        assertEquals(OverviewState.Malformed(MalformedPart.Overview), stateAfterReading(channel))
    }

    @Test
    fun aProtocolFailureIsMalformed() {
        assertEquals(OverviewState.Malformed(MalformedPart.Answer), failingWith(ChannelFailure.Protocol("bad id")))
    }

    @Test
    fun anIoFailureIsItsOwnCase() {
        assertEquals(OverviewState.IoFailed, failingWith(ChannelFailure.Io("broken pipe")))
    }

    @Test
    fun anUnknownFailureIsItsOwnCase() {
        assertEquals(OverviewState.Failed, failingWith(ChannelFailure.Other("new")))
    }

    @Test
    fun anEndedChannelIsClosedAndReleased() {
        for (failure in listOf(ChannelFailure.Closed, ChannelFailure.AlreadyClosed)) {
            val repo = repository()
            val channel = FakeChannel.failing(failure)
            repo.connect(channel)
            harness.settle()
            assertEquals(OverviewState.Closed(ClosedCause.ChannelEnded), repo.state.value)
            assertEquals(1, channel.finishes.get())

            // Nothing is left to call.
            repo.refresh()
            harness.settle()
            assertEquals(1, channel.calls.size)
        }
    }

    @Test
    fun closingFinishesTheChannelOnce() {
        val repo = repository()
        val channel = FakeChannel()
        repo.connect(channel)
        harness.settle()
        repo.close()
        repo.close()
        harness.settle()
        assertEquals(1, channel.finishes.get())
        assertEquals(OverviewState.Closed(ClosedCause.RepositoryClosed), repo.state.value)
    }

    @Test
    fun cancellingTheScopeRightAfterClosingStillFinishes() {
        val repo = repository()
        val channel = FakeChannel()
        repo.connect(channel)
        harness.settle()
        val release = harness.hold()
        repo.close()
        harness.scope.cancel()
        release()
        harness.settle()
        assertEquals(1, channel.finishes.get())
    }

    @Test
    fun closingAfterTheScopeWasCancelledStillFinishes() {
        val repo = repository()
        val channel = FakeChannel()
        repo.connect(channel)
        harness.settle()
        harness.scope.cancel()
        repo.close()
        harness.settle()
        assertEquals(1, channel.finishes.get())
    }

    @Test
    fun aChannelGivenAfterClosingIsFinishedAndNotCalled() {
        val repo = repository()
        repo.close()
        val channel = FakeChannel()
        repo.connect(channel)
        harness.settle()
        assertEquals(0, channel.calls.size)
        assertEquals(1, channel.finishes.get())
        assertEquals(OverviewState.Closed(ClosedCause.RepositoryClosed), repo.state.value)
    }

    @Test
    fun aNewChannelReplacesTheOldOneAndItsLateAnswerIsDropped() {
        val repo = repository()
        val held = HeldAnswer(CallResult.Failed(ChannelFailure.TimedOut))
        val old = FakeChannel { held.answer() }
        repo.connect(old)
        held.awaitEntered()

        val new = FakeChannel()
        repo.connect(new)
        held.release()
        harness.settle()

        // The old call's timeout came back after the new channel was given and is dropped.
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
        assertEquals(1, old.finishes.get())
        assertEquals(1, new.calls.size)
        assertEquals(0, new.finishes.get())
    }

    @Test
    fun aReadQueuedBeforeClosingSendsNothing() {
        val repo = repository()
        val channel = FakeChannel()
        val release = harness.hold()
        repo.connect(channel)
        repo.close()
        release()
        harness.settle()
        assertEquals(0, channel.calls.size)
        assertEquals(1, channel.finishes.get())
        assertEquals(OverviewState.Closed(ClosedCause.RepositoryClosed), repo.state.value)
    }

    @Test
    fun aReadQueuedBeforeReplacingSendsNothing() {
        val repo = repository()
        val old = FakeChannel()
        val new = FakeChannel()
        val release = harness.hold()
        repo.connect(old)
        repo.connect(new)
        release()
        harness.settle()
        assertEquals(0, old.calls.size)
        assertEquals(1, old.finishes.get())
        assertEquals(1, new.calls.size)
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun closingOnLoadingIsNotOverwritten() {
        val repo = repository()
        val channel = FakeChannel()
        // An unconfined collector runs inside the repository's own call when the state changes.
        val collector =
            harness.scope.launch {
                repo.state.collect { if (it == OverviewState.Loading) repo.close() }
            }
        repo.connect(channel)
        harness.settle()
        collector.cancel()
        assertEquals(OverviewState.Closed(ClosedCause.RepositoryClosed), repo.state.value)
        assertEquals(0, channel.calls.size)
        assertEquals(1, channel.finishes.get())
    }

    @Test
    fun aChannelGivenOnLoadingWins() {
        val repo = repository()
        val first = FakeChannel()
        val second = FakeChannel()
        val given = AtomicBoolean(false)
        val collector =
            harness.scope.launch {
                repo.state.collect {
                    if (it == OverviewState.Loading && given.compareAndSet(false, true)) repo.connect(second)
                }
            }
        repo.connect(first)
        harness.settle()
        collector.cancel()
        assertEquals(0, first.calls.size)
        assertEquals(1, first.finishes.get())
        assertEquals(1, second.calls.size)
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun anImmediateDispatcherReadsAfterTheChangeIsPublished() {
        // With a dispatcher that runs work at once, the read must still start only after connect
        // left the lock and published Loading, or Loading would overwrite the list.
        val repo = repository(io = Dispatchers.Unconfined)
        val seen = CopyOnWriteArrayList<OverviewState>()
        val channel =
            FakeChannel {
                seen += repo.state.value
                CallResult.Ok(R3_REPLY)
            }
        repo.connect(channel)
        assertEquals(listOf<OverviewState>(OverviewState.Loading), seen)
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
    }

    @Test
    fun aRefreshFromAnImmediateCollectorRunsOutsideTheLock() {
        // The work and the state collector both run at once on the calling thread, so the
        // collector's refresh comes in while connect still holds the lock.
        lateinit var repo: RemoteTastyOverview
        val heldLock = CopyOnWriteArrayList<Boolean>()
        val channel = FakeChannel(probe = { heldLock += Thread.holdsLock(repo.lock) })
        repo = repository(io = Dispatchers.Unconfined)
        val refreshed = AtomicBoolean(false)
        val collector =
            harness.scope.launch {
                repo.state.collect {
                    if (it == OverviewState.Loading && refreshed.compareAndSet(false, true)) repo.refresh()
                }
            }
        repo.connect(channel)
        collector.cancel()

        assertTrue(refreshed.get())
        assertEquals(OverviewState.Listed(R3_OVERVIEW), repo.state.value)
        assertEquals(1, channel.calls.size)
        assertEquals(listOf(false, false), heldLock)
    }

    @Test
    fun aCloseFromAnImmediateCollectorEndsOutsideTheLock() {
        lateinit var repo: RemoteTastyOverview
        val heldLock = CopyOnWriteArrayList<Boolean>()
        val channel = FakeChannel(probe = { heldLock += Thread.holdsLock(repo.lock) })
        repo = repository(io = Dispatchers.Unconfined)
        val collector =
            harness.scope.launch {
                repo.state.collect { if (it == OverviewState.Loading) repo.close() }
            }
        repo.connect(channel)
        collector.cancel()

        assertEquals(OverviewState.Closed(ClosedCause.RepositoryClosed), repo.state.value)
        assertEquals(0, channel.calls.size)
        assertEquals(1, channel.finishes.get())
        assertEquals(listOf(false), heldLock)
    }

    @Test
    fun anAnswerThatComesBackAfterClosingIsDropped() {
        val repo = repository()
        val held = HeldAnswer(CallResult.Ok(R3_REPLY))
        val channel = FakeChannel { held.answer() }
        repo.connect(channel)
        held.awaitEntered()
        repo.close()
        held.release()
        harness.settle()
        assertEquals(OverviewState.Closed(ClosedCause.RepositoryClosed), repo.state.value)
        assertEquals(1, channel.finishes.get())
    }
}
