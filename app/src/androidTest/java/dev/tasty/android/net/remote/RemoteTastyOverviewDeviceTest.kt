package dev.tasty.android.net.remote

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.core.RemoteSurface
import dev.tasty.android.core.RemoteWorkspace
import dev.tasty.android.core.RemoteWorkspaceOverview
import dev.tasty.android.net.AppSide
import dev.tasty.android.net.AppSignalSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.ChannelTransport
import uniffi.tasty_net.LocalSide
import uniffi.tasty_net.NoHandle
import uniffi.tasty_net.PeerRecord
import uniffi.tasty_net.ReadEnd
import uniffi.tasty_net.RequestChannel
import uniffi.tasty_net.RequestFailure
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reads answers through the real Rust readers and the generated request channel types: a fake
 * [RequestChannel] (made without a native object) answers with text or throws the generated
 * [RequestFailure], and [NetRequestChannel] carries it to the repository.
 */
@RunWith(AndroidJUnit4::class)
class RemoteTastyOverviewDeviceTest {
    private val executor = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
        executor.shutdownNow()
    }

    /**
     * A request channel with no native object behind it. Like the generated object, it throws
     * [IllegalStateException] from a call that starts after `close()`.
     */
    private class FakeRequestChannel(
        private val answer: () -> String,
    ) : RequestChannel(NoHandle) {
        val finishes = AtomicInteger()
        val calls = AtomicInteger()

        override fun peer() =
            PeerRecord(
                deviceId = "device",
                instanceId = INSTANCE,
                holder = null,
                caps = listOf(RemoteTastyOverview.NET_REQUEST),
                transport = ChannelTransport.SSH,
                localSide = LocalSide.DIALER,
                localHolds = false,
            )

        override fun hasCap(name: String): Boolean {
            checkAlive()
            return name == RemoteTastyOverview.NET_REQUEST
        }

        override fun call(
            method: String,
            paramsJson: String,
            timeout: Duration,
        ): String {
            checkAlive()
            calls.incrementAndGet()
            return answer()
        }

        private fun checkAlive() {
            if (uniffiIsDestroyed) error("RequestChannel object has already been destroyed")
        }

        override fun finish() {
            finishes.incrementAndGet()
        }
    }

    /** App signals that stay in the foreground and send nothing. */
    private object InFront : AppSignalSource {
        override val events: Flow<Nothing> = MutableSharedFlow()

        override fun current() = AppSide(foreground = true, transition = 1, backgroundTransition = 0)
    }

    private fun repository() =
        RemoteTastyOverview(
            signals = InFront,
            source = { null },
            scope = scope,
            interpreter = NativeOverviewInterpreter,
            io = executor.asCoroutineDispatcher(),
            onAppDefect = {},
        )

    private fun settle() {
        repeat(4) { executor.submit {}.get(5, TimeUnit.SECONDS) }
    }

    private fun stateAfterReading(answer: () -> String): OverviewState {
        val repo = repository()
        repo.connect(NetRequestChannel(FakeRequestChannel(answer)))
        settle()
        return repo.state.value
    }

    @Test
    fun theReplyIsReadByTheRustReader() {
        val expected =
            RemoteWorkspaceOverview(
                workspaces =
                    listOf(
                        RemoteWorkspace(
                            id = 1u,
                            name = "main",
                            subtitle = "~/src",
                            busyCount = 1uL,
                            mirror = false,
                            wsHolder = null,
                            surfaces =
                                listOf(
                                    RemoteSurface(10u, "terminal", "zsh", true, null, null),
                                    RemoteSurface(11u, "explorer", "files", false, 7u, 42uL),
                                ),
                        ),
                    ),
                capabilities = listOf("workspace.overview"),
            )
        assertEquals(OverviewState.Listed(expected, INSTANCE), stateAfterReading { R3_REPLY_JSON })
    }

    @Test
    fun aMissingMethodIsUnsupported() {
        val state = stateAfterReading { throw RequestFailure.Remote("""{"code":-32601,"message":"x"}""") }
        assertEquals(OverviewState.Unsupported, state)
    }

    @Test
    fun aStringOrFractionalCodeIsAnOrdinaryRemoteError() {
        assertEquals(
            OverviewState.RemoteError(code = "\"-32601\"", message = null),
            stateAfterReading { throw RequestFailure.Remote("""{"code":"-32601"}""") },
        )
        assertEquals(
            OverviewState.RemoteError(code = "-32601.0", message = null),
            stateAfterReading { throw RequestFailure.Remote("""{"code":-32601.0}""") },
        )
    }

    @Test
    fun aResponseTooLargeIsNotAnEmptyList() {
        assertEquals(OverviewState.ResponseTooLarge, stateAfterReading { throw RequestFailure.ResponseTooLarge() })
    }

    @Test
    fun anArrayReplyIsMalformed() {
        assertEquals(OverviewState.Malformed(MalformedPart.Overview), stateAfterReading { "[]" })
    }

    @Test
    fun closingFinishesTheChannelAndFreesItsHandle() {
        val repo = repository()
        val channel = FakeRequestChannel { R3_REPLY_JSON }
        repo.connect(NetRequestChannel(channel))
        settle()
        repo.close()
        settle()
        assertEquals(1, channel.finishes.get())
        assertTrue(channel.uniffiIsDestroyed)
    }

    @Test
    fun aCallAfterFinishingIsAlreadyClosed() {
        val channel = FakeRequestChannel { R3_REPLY_JSON }
        val adapter = NetRequestChannel(channel)
        adapter.finish()
        adapter.finish()
        assertEquals(1, channel.finishes.get())
        assertTrue(channel.uniffiIsDestroyed)

        assertEquals(
            CallResult.Failed(ChannelFailure.AlreadyClosed),
            adapter.call(RemoteTastyOverview.METHOD, RemoteTastyOverview.PARAMS, Duration.ofSeconds(1)),
        )
        assertFalse(adapter.hasCap(RemoteTastyOverview.NET_REQUEST))
        assertEquals(0, channel.calls.get())
    }

    @Test
    fun aHandleFreedUnderACallIsAlreadyClosed() {
        // The fake has no native object; once closed it throws the IllegalStateException that the
        // generated binding throws from a call after its handle was freed. Closing it without the
        // adapter's finish lets the adapter's own check pass, so this checks that the adapter turns
        // that exception into AlreadyClosed and false. It frees no real handle and makes no
        // generated call or hasCap.
        val channel = FakeRequestChannel { R3_REPLY_JSON }
        val adapter = NetRequestChannel(channel)
        channel.close()

        assertEquals(
            CallResult.Failed(ChannelFailure.AlreadyClosed),
            adapter.call(RemoteTastyOverview.METHOD, RemoteTastyOverview.PARAMS, Duration.ofSeconds(1)),
        )
        assertFalse(adapter.hasCap(RemoteTastyOverview.NET_REQUEST))
    }

    @Test
    fun everyRequestFailureHasItsCase() {
        val cases =
            listOf(
                RequestFailure.Remote("{}") to ChannelFailure.Remote("{}"),
                RequestFailure.TimedOut() to ChannelFailure.TimedOut,
                RequestFailure.Closed(ReadEnd.PEER_CLOSED) to ChannelFailure.Closed,
                RequestFailure.AlreadyClosed() to ChannelFailure.AlreadyClosed,
                RequestFailure.Io("io") to ChannelFailure.Io("io"),
                RequestFailure.Protocol("bad") to ChannelFailure.Protocol("bad"),
                RequestFailure.ResponseTooLarge() to ChannelFailure.ResponseTooLarge,
                RequestFailure.InvalidParams("json") to ChannelFailure.InvalidParams("json"),
                RequestFailure.Other("new") to ChannelFailure.Other("new"),
            )
        for ((failure, expected) in cases) {
            assertEquals(expected, failure.toChannelFailure())
        }
    }

    private companion object {
        const val INSTANCE = "instance"

        /** A reply of the R3 answer's shape: one workspace with two surfaces. */
        const val R3_REPLY_JSON =
            """{"workspaces":[{"id":1,"name":"main","subtitle":"~/src","busy_count":1,"mirror":false,""" +
                """"surfaces":[{"id":10,"kind":"terminal","title":"zsh","busy":true},""" +
                """{"id":11,"kind":"explorer","title":"files","busy":false,"holder":7,"granted_seq":42}]}],""" +
                """"capabilities":["workspace.overview"]}"""
    }
}
