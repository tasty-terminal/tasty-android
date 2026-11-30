package dev.tasty.android.net.remote

import dev.tasty.android.core.RemoteErrorKind
import dev.tasty.android.core.RemoteSurface
import dev.tasty.android.core.RemoteWorkspace
import dev.tasty.android.core.RemoteWorkspaceOverview
import dev.tasty.android.net.AppEvent
import dev.tasty.android.net.AppSide
import dev.tasty.android.net.AppSignalSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A reply of the R3 answer's shape: one workspace with two surfaces, as the remote sends it. The
 * fake readers below map exactly this text to [R3_OVERVIEW], so a test sees it reach the reader as
 * the channel returned it.
 */
const val R3_REPLY =
    """{"workspaces":[{"id":1,"name":"main","subtitle":"~/src","busy_count":1,"mirror":false,""" +
        """"surfaces":[{"id":10,"kind":"terminal","title":"zsh","busy":true},""" +
        """{"id":11,"kind":"explorer","title":"files","busy":false,"holder":7,"granted_seq":42}]}],""" +
        """"capabilities":["workspace.overview"]}"""

/** A reply whose `result` is a JSON array. */
const val ARRAY_REPLY = "[]"

val R3_OVERVIEW =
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

/**
 * Stands in for the Rust readers. It knows [R3_REPLY] and the error objects in [errors]; anything
 * else is malformed, as the real readers say for an array or an unknown text.
 */
class FakeInterpreter(
    private val errors: Map<String, RemoteErrorKind> = ERRORS,
) : OverviewInterpreter {
    val parsed = CopyOnWriteArrayList<String>()

    override fun parseOverview(json: String): RemoteWorkspaceOverview? {
        parsed += json
        return if (json == R3_REPLY) R3_OVERVIEW else null
    }

    override fun classifyError(errorJson: String): RemoteErrorKind = errors[errorJson] ?: RemoteErrorKind.Malformed

    companion object {
        const val NOT_FOUND = """{"code":-32601,"message":"x"}"""
        const val STRING_CODE = """{"code":"-32601"}"""
        const val FLOAT_CODE = """{"code":-32601.0}"""

        /** What the real classifier says for these objects (its own tests are in remote_error.rs). */
        val ERRORS: Map<String, RemoteErrorKind> =
            mapOf(
                NOT_FOUND to RemoteErrorKind.MethodNotFound,
                STRING_CODE to RemoteErrorKind.Other(code = "\"-32601\"", message = null),
                FLOAT_CODE to RemoteErrorKind.Other(code = "-32601.0", message = null),
            )
    }
}

/**
 * A channel whose calls answer with [answer] (given the call's index from 0). Like the generated
 * object once its handle is freed, it throws [IllegalStateException] from a call after [finish].
 */
class FakeChannel(
    private val caps: Set<String> = setOf(RemoteTastyOverview.NET_REQUEST),
    // Runs at the start of hasCap, call and finish, for checks of where they run.
    private val probe: () -> Unit = {},
    // Last, so that a trailing lambda is the answer.
    private val answer: (Int) -> CallResult = { CallResult.Ok(R3_REPLY) },
) : OverviewChannel {
    data class Call(
        val method: String,
        val paramsJson: String,
        val timeout: Duration,
    )

    val calls = CopyOnWriteArrayList<Call>()
    val finishes = AtomicInteger()

    override fun hasCap(name: String): Boolean {
        probe()
        checkAlive()
        return name in caps
    }

    override fun call(
        method: String,
        paramsJson: String,
        timeout: Duration,
    ): CallResult {
        probe()
        checkAlive()
        val index = calls.size
        calls += Call(method, paramsJson, timeout)
        return answer(index)
    }

    override fun finish() {
        probe()
        finishes.incrementAndGet()
    }

    private fun checkAlive() = check(finishes.get() == 0) { "already destroyed" }

    companion object {
        fun failing(failure: ChannelFailure) = FakeChannel { CallResult.Failed(failure) }
    }
}

/** A call that waits until the test lets it answer. */
class HeldAnswer(
    private val result: CallResult,
) {
    private val entered = CountDownLatch(1)
    private val released = CountDownLatch(1)

    fun answer(): CallResult {
        entered.countDown()
        check(released.await(5, TimeUnit.SECONDS)) { "the test did not release the call" }
        return result
    }

    fun awaitEntered() = check(entered.await(5, TimeUnit.SECONDS)) { "the call did not start" }

    fun release() = released.countDown()
}

/**
 * App signals for the tests, numbered as `AppSignals` numbers them, starting on the side given.
 * A switch and the delivery of its event are separate: [switchTo] publishes the new side at once
 * and only returns the event, so a test can deliver it later or never (an event lost from the
 * buffer). The query always gives the latest switch.
 */
class FakeSignals(
    foreground: Boolean = true,
) : AppSignalSource {
    private val flow = MutableSharedFlow<AppEvent>(extraBufferCapacity = 64)
    override val events: Flow<AppEvent> = flow

    @Volatile
    private var side =
        if (foreground) AppSide(foreground = true, transition = 1, backgroundTransition = 0) else AppSide.NotStarted

    /** Runs once, inside the next query, after the query has read the side it returns. */
    @Volatile
    var onQuery: (() -> Unit)? = null

    override fun current(): AppSide {
        val seen = side
        onQuery?.let {
            onQuery = null
            it()
        }
        return seen
    }

    /** Switches to [foreground] (again in front: a replayed start) and returns its event, not delivered. */
    fun switchTo(foreground: Boolean): AppEvent =
        synchronized(this) {
            val number = side.transition + 1
            side = AppSide(foreground, number, if (foreground) side.backgroundTransition else number)
            if (foreground) AppEvent.Foreground(number) else AppEvent.Background(number)
        }

    /** Delivers [events] to the collectors now, from this thread. */
    fun deliver(vararg events: AppEvent) {
        for (event in events) check(flow.tryEmit(event))
    }

    /** Switches to [foreground] and delivers its event at once. */
    fun send(foreground: Boolean) = deliver(switchTo(foreground))
}

/**
 * Runs the repository's blocking work on one thread, so [settle] can wait until it has all run.
 * The repository's own scope is unconfined, so its collector runs on the calling thread.
 */
class OverviewHarness : AutoCloseable {
    /** What escaped the repository's work; [close] fails the test when there is any. */
    val escaped = CopyOnWriteArrayList<Throwable>()

    private val executor =
        Executors.newSingleThreadExecutor { task ->
            // A failure that hold() put in escaped already is not added twice.
            Thread(task, "overview-io").apply { setUncaughtExceptionHandler { _, e -> escaped.addIfAbsent(e) } }
        }
    val io = executor.asCoroutineDispatcher()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val defects = CopyOnWriteArrayList<String>()

    /** The app signals the repository follows, in the foreground at first; sent from the test thread. */
    val signals = FakeSignals()

    /** Waits until the work queued on [io], and the work it queued in turn, has run. */
    fun settle() {
        repeat(SETTLE_ROUNDS) { executor.submit {}.get(5, TimeUnit.SECONDS) }
    }

    /**
     * Keeps the work thread busy until the returned function is called, so work queued meanwhile
     * waits as it would behind another task. If the function is not called in time the thread is
     * let go, since the queued work may then have run too early: the failure is put in [escaped] on
     * the work thread before it goes on, so [close] fails the test.
     */
    fun hold(): () -> Unit {
        val released = CountDownLatch(1)
        val started = CountDownLatch(1)
        executor.execute {
            started.countDown()
            val freed =
                try {
                    released.await(5, TimeUnit.SECONDS)
                } catch (e: InterruptedException) {
                    false
                }
            if (!freed) {
                val failure = IllegalStateException("the test did not release the work thread")
                escaped += failure
                throw failure
            }
        }
        check(started.await(5, TimeUnit.SECONDS))
        return { released.countDown() }
    }

    override fun close() {
        scope.cancel()
        executor.shutdownNow()
        // Waits for the work thread, so a failure it is still putting in escaped is not missed.
        check(executor.awaitTermination(5, TimeUnit.SECONDS)) { "the work thread did not end" }
        check(escaped.isEmpty()) { "the repository's work threw: $escaped" }
    }

    private companion object {
        // A read queues at most one finish after it, so a few rounds empty the queue.
        const val SETTLE_ROUNDS = 4
    }
}
