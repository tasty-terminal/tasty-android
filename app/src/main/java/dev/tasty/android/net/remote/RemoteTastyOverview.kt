package dev.tasty.android.net.remote

import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import dev.tasty.android.core.RemoteErrorKind
import dev.tasty.android.net.AppSignalSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.Duration

/** Work numbered under the lock, to start once the lock is released. */
private typealias Start = () -> Unit

/**
 * Reads the workspaces of one remote Tasty over a request channel and keeps the outcome in
 * [state]. It does not open channels: the code that opens one hands it over with [connect].
 *
 * The repository owns the channel it was given: it alone ends it, with [OverviewChannel.finish]
 * once, when the channel is replaced, has ended or the repository is closed. Calls and ends run on
 * [io]; the public calls return at once and may come from any thread.
 *
 * The list is read when a channel is given (the first read, and again after a reconnect), on
 * [refresh], and when the app comes back to the foreground. Changes of who holds a surface are not
 * followed; that comes with a later stage.
 *
 * App signals ([AppSignalSource], `AppSignals` in the app) are followed by four rules:
 * 1. Their events are collected from the constructor on, before any channel is given, because the
 *    signals keep no past events for a late collector.
 * 2. Whether the app is in the foreground comes from the signals' query
 *    ([AppSignalSource.current]), which gives the side together with the number of the latest
 *    switch and of the latest switch to the background. The query is read at the start and at
 *    every signal, and only the query decides: an event says only that something happened, and a
 *    collector that falls behind loses the oldest events (`AppSignals.BUFFER`). A switch whose
 *    number was applied already changes nothing, so an event taken late does not open or read
 *    twice. When one signal catches up with several switches, what the latest side needs is
 *    scheduled once: ending the old channel, opening a new one, or reading again through the one
 *    there is. Which of these an order of switches schedules, and when that reaches the remote
 *    (rule 4 among others), is pinned by `follow`, `RemoteTastyOverviewSignalsTest` and
 *    `RemoteTastyOverviewTest`.
 * 3. While the app is in the background no request is sent, from when the repository has applied
 *    the switch to the background. Going to the background (a query that says background with a
 *    newer number) ends the channel with [OverviewChannel.finish] (not left to the garbage
 *    collector) and keeps its remote to open again; a channel given then is ended at once, and
 *    [refresh] does nothing. A channel used before a switch to the background is ended also when
 *    the query already says foreground again by the time that switch is applied. Coming back asks
 *    [source] for a new channel to the same remote and reads the list through it, once per return
 *    (rule 2).
 * 4. Every read and every reopen gets a number, and a new read, a new channel, going to the
 *    background or [close] takes the next one. A result whose number is no longer the current one
 *    is dropped, so an answer that comes back after its channel was replaced or ended never
 *    overwrites a newer state, and a channel reopened too late is ended unused.
 *
 * @param signals the app signals. Their events are collected until [close]; their query is read
 *   after collecting started, so a switch in between is not lost, and again for every signal, from
 *   the thread that collects them.
 * @param source opens the channel again after the app comes back to the foreground.
 * @param scope collects the signals' events and runs the reads. Ending a channel does not depend
 *   on it.
 * @param requiredCapabilities capability names the overview must list, or the state is
 *   [OverviewState.MissingCapabilities]. The tasty contract has not named any yet.
 * @param onAppDefect records a failure that only a defect of the app can cause.
 */
class RemoteTastyOverview(
    private val signals: AppSignalSource,
    private val source: OverviewChannelSource,
    private val scope: CoroutineScope,
    private val interpreter: OverviewInterpreter = NativeOverviewInterpreter,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val requiredCapabilities: Set<String> = REQUIRED_CAPABILITIES,
    private val callTimeout: Duration = CALL_TIMEOUT,
    private val onAppDefect: (String) -> Unit = { Log.e(TAG, it) },
) {
    // Internal so the tests can check that calls to the remote run outside it.
    @VisibleForTesting
    internal val lock = Any()

    // Channels are ended here, not on the caller's scope, so cancelling that scope (for example
    // right after close) does not skip an end.
    private val ending = CoroutineScope(SupervisorJob() + io)
    private val mutableState = MutableStateFlow<OverviewState>(OverviewState.Idle)

    /** The outcome of the latest read. */
    val state: StateFlow<OverviewState> = mutableState.asStateFlow()

    // Guarded by lock.
    private var channel: OverviewChannel? = null
    private var generation = 0L
    private var closed = false
    private var foreground = false

    // The number of the latest switch applied (rule 2); UNSEEN before the first query.
    private var applied = UNSEEN

    // Set once a channel was given: there is a remote to open again after the background, also
    // when its channel ended on its own before that.
    private var remembered = false

    // Work queued by a call made while this thread held the lock, to run once it is released.
    private val waiting = ArrayDeque<Start>()

    // Rule 1: started before the constructor returns, so the signals sent after it reach it (the
    // oldest are lost only if it falls behind; rule 2 covers that).
    private val follower: Job =
        scope.launch(start = CoroutineStart.UNDISPATCHED) { signals.events.collect { follow() } }

    init {
        // Rule 2: the side the app is on now, asked after collecting started.
        follow()
    }

    /**
     * Takes [channel] over and reads the overview through it. A channel given before is ended. Give
     * a new channel after a reconnect; the list is read again through it.
     */
    fun connect(channel: OverviewChannel) {
        val previous: OverviewChannel?
        var start: Start? = null
        synchronized(lock) {
            when {
                closed -> {
                    previous = channel
                }

                !foreground -> {
                    // Rule 3: no channel is kept in the background; the foreground opens it again.
                    previous = channel
                    remembered = true
                    publishLocked(OverviewState.Closed(ClosedCause.InBackground))
                }

                else -> {
                    previous = this.channel
                    this.channel = channel
                    remembered = true
                    start = readLocked(channel)
                    publishLocked(OverviewState.Loading)
                }
            }
        }
        previous?.let(::finishLater)
        runUnlocked(start)
    }

    /** Reads the overview again through the current channel. Without one it does nothing. */
    fun refresh() {
        val start =
            synchronized(lock) {
                if (closed || !foreground) return
                channel?.let(::readLocked)
            }
        runUnlocked(start)
    }

    /**
     * Whether a read would need a new channel: the repository is open, the app is in the foreground,
     * and there is no channel (none was given, or the one given ended or was dropped).
     */
    fun needsChannel(): Boolean = synchronized(lock) { !closed && foreground && channel == null }

    /**
     * Ends the channel because the connection under it is gone (the network went away), and drops
     * a read or a reopen still running (rule 4). The state is [ClosedCause.ChannelEnded]; the code
     * that opens channels gives a new one when it can.
     */
    fun drop() {
        val previous: OverviewChannel?
        synchronized(lock) {
            if (closed) return
            generation++
            previous = channel
            channel = null
            publishLocked(OverviewState.Closed(ClosedCause.ChannelEnded))
        }
        previous?.let(::finishLater)
        runUnlocked()
    }

    /** Ends the channel and stops following the app signals; the repository does nothing after this. */
    fun close() {
        val previous: OverviewChannel?
        synchronized(lock) {
            if (closed) return
            closed = true
            follower.cancel()
            generation++
            previous = channel
            channel = null
            publishLocked(OverviewState.Closed(ClosedCause.RepositoryClosed))
        }
        previous?.let(::finishLater)
        runUnlocked()
    }

    /**
     * Applies the side the signals' query gives now, if its switch is newer than the one applied
     * (rule 2). Every signal comes here, whatever its kind: a network signal changes nothing else,
     * since a new network may break the channel and the code that opened it gives a new one. What
     * each order of switches schedules is pinned by `RemoteTastyOverviewSignalsTest`.
     */
    private fun follow() {
        val previous: OverviewChannel?
        var start: Start? = null
        synchronized(lock) {
            if (closed) return
            val seen = signals.current()
            if (seen.transition <= applied) return
            val wasForeground = foreground
            val wentBack = !seen.foreground || seen.backgroundTransition > applied
            applied = seen.transition
            foreground = seen.foreground
            if (wasForeground && !wentBack) {
                // Switched to the foreground again while staying in front: read again through the
                // channel there is. A channel that ended in front is given again by its opener.
                previous = null
                start = channel?.let(::readLocked)
            } else {
                // Rule 3: a channel kept from before the background is ended, and rule 4 drops an
                // answer or a reopen still running.
                previous = channel.takeIf { wasForeground }
                if (wasForeground) {
                    generation++
                    channel = null
                }
                // Rule 3: coming back opens the remembered remote again.
                if (seen.foreground && remembered) start = reopenLocked()
                if (previous != null) publishLocked(OverviewState.Closed(ClosedCause.InBackground))
            }
        }
        previous?.let(::finishLater)
        runUnlocked(start)
    }

    /** Numbers a reopen; it starts when the returned [Start] is called, after the lock is released. */
    private fun reopenLocked(): Start {
        val number = ++generation
        return {
            scope.launch(io) {
                // Started late: the app went back or something else took its place.
                if (!isCurrent(number)) return@launch
                // Null: nothing to reopen or it could not be opened; the state stays closed.
                val reopened = reopenOrNull() ?: return@launch
                var start: Start? = null
                val late: Boolean
                synchronized(lock) {
                    late = number != generation
                    if (!late) {
                        channel = reopened
                        start = readLocked(reopened)
                        publishLocked(OverviewState.Loading)
                    }
                }
                if (late) finishLater(reopened)
                runUnlocked(start)
            }
        }
    }

    /**
     * [OverviewChannelSource.reopen], with a failure that it throws despite its contract taken as
     * "could not be opened", so it does not escape the work and end the app.
     */
    @WorkerThread
    private fun reopenOrNull(): OverviewChannel? =
        try {
            source.reopen()
        } catch (_: Exception) {
            onAppDefect("the channel source threw instead of returning null")
            null
        }

    /**
     * Numbers a read through [channel]; it starts when the returned [Start] is called, after the
     * lock is released. Work is never launched under the lock: with a dispatcher that runs at once
     * (`Dispatchers.Unconfined`) it would run there, with the lock held, before the change that
     * queued it has published its state.
     */
    private fun readLocked(channel: OverviewChannel): Start {
        val number = ++generation
        return {
            scope.launch(io) {
                val next = read(number, channel) ?: return@launch
                settle(number, channel, next)
            }
        }
    }

    /**
     * Whether work numbered [number] may still start: nothing replaced it, the app is in the
     * foreground and the repository is open. Work checks it right before each step that reaches the
     * remote, so a read queued just before the app went back, the channel was replaced or the
     * repository was closed sends nothing.
     */
    private fun isCurrent(number: Long): Boolean = synchronized(lock) { !closed && foreground && number == generation }

    /** The state the read ends in, or null when it was no longer current before sending. */
    @WorkerThread
    private fun read(
        number: Long,
        channel: OverviewChannel,
    ): OverviewState? {
        if (!isCurrent(number)) return null
        if (!channel.hasCap(NET_REQUEST)) return OverviewState.RequestsNotOffered
        if (!isCurrent(number)) return null
        return when (val result = channel.call(METHOD, PARAMS, callTimeout)) {
            is CallResult.Ok -> listed(result.resultJson, channel.instanceId)
            is CallResult.Failed -> failed(result.failure)
        }
    }

    private fun listed(
        json: String,
        instanceId: String?,
    ): OverviewState {
        val overview = interpreter.parseOverview(json) ?: return OverviewState.Malformed(MalformedPart.Overview)
        val missing = requiredCapabilities - overview.capabilities.toSet()
        return if (missing.isEmpty()) {
            OverviewState.Listed(overview, instanceId)
        } else {
            OverviewState.MissingCapabilities(missing, overview, instanceId)
        }
    }

    private fun failed(failure: ChannelFailure): OverviewState =
        when (failure) {
            is ChannelFailure.Remote -> remoteError(interpreter.classifyError(failure.errorJson))
            ChannelFailure.TimedOut -> OverviewState.TimedOut
            ChannelFailure.Closed, ChannelFailure.AlreadyClosed -> OverviewState.Closed(ClosedCause.ChannelEnded)
            is ChannelFailure.Io -> OverviewState.IoFailed
            is ChannelFailure.Protocol -> OverviewState.Malformed(MalformedPart.Answer)
            ChannelFailure.ResponseTooLarge -> OverviewState.ResponseTooLarge
            is ChannelFailure.InvalidParams -> invalidParams()
            is ChannelFailure.Other -> OverviewState.Failed
        }

    private fun invalidParams(): OverviewState {
        // The parameters are a constant of this file, so only the case is recorded, not the detail.
        onAppDefect("$METHOD was sent parameters that are not JSON text")
        return OverviewState.InvalidParams
    }

    private fun remoteError(kind: RemoteErrorKind): OverviewState =
        when (kind) {
            RemoteErrorKind.MethodNotFound -> OverviewState.Unsupported
            is RemoteErrorKind.Other -> OverviewState.RemoteError(kind.code, kind.message)
            RemoteErrorKind.Malformed -> OverviewState.Malformed(MalformedPart.ErrorObject)
        }

    private fun settle(
        number: Long,
        channel: OverviewChannel,
        next: OverviewState,
    ) {
        val ended: OverviewChannel?
        synchronized(lock) {
            if (number != generation) return
            // A channel that ended answers nothing more; release it.
            ended = channel.takeIf { next == OverviewState.Closed(ClosedCause.ChannelEnded) && this.channel === it }
            if (ended != null) this.channel = null
            publishLocked(next)
        }
        ended?.let(::finishLater)
        runUnlocked()
    }

    /**
     * Sets [state]. It is the last step of every change under the lock: a collector that resumes on
     * this thread may call back in (the lock lets the same thread in again), and it must find the
     * change done, with any new work already numbered, so that its own change wins.
     */
    private fun publishLocked(next: OverviewState) {
        mutableState.value = next
    }

    private fun finishLater(channel: OverviewChannel) {
        runUnlocked { ending.launch { channel.finish() } }
    }

    /**
     * Runs [work] outside the lock, then the work that waits. Every read, reopen and end starts
     * here. A state collector that resumes on this thread inside [publishLocked] can call back in
     * (refresh, close) while the outer call still holds the lock; work started there is only
     * queued, still under that lock. The outer call, or any other call that empties the queue
     * once the outer call has released the lock (which may be before the outer call returns), runs
     * it outside the lock. Adding work holds the lock and so does taking it from the queue;
     * running it never does.
     */
    private fun runUnlocked(work: Start? = null) {
        if (Thread.holdsLock(lock)) {
            if (work != null) waiting.addLast(work)
            return
        }
        var next = work ?: takeWaiting()
        while (next != null) {
            next()
            next = takeWaiting()
        }
    }

    private fun takeWaiting(): Start? = synchronized(lock) { waiting.removeFirstOrNull() }

    companion object {
        private const val TAG = "RemoteTastyOverview"

        // Below every switch number, so the first query is always applied.
        private const val UNSEEN = -1L

        /** The capability a peer offers when it takes requests on the channel. */
        const val NET_REQUEST = "net.request"

        /** The read-only method that returns the workspaces and server capabilities (R3). */
        const val METHOD = "workspace.overview"

        /**
         * The parameters of [METHOD]. The method takes none: the remote does not read its params,
         * so other keys are ignored rather than refused. The binding always takes parameter text
         * and refuses text that is not JSON, so the app sends the empty object.
         */
        const val PARAMS = "{}"

        /**
         * How long one overview call waits for its answer once the request is written; writing it
         * is not counted. A person is waiting on the list, and the answer is one small state read,
         * so a remote that has not answered within 10 seconds of the request is shown as timed out
         * rather than left loading. The channel stays open and a refresh tries again.
         */
        val CALL_TIMEOUT: Duration = Duration.ofSeconds(10)

        /** The capability names the overview must list. None until the tasty contract names some. */
        val REQUIRED_CAPABILITIES: Set<String> = emptySet()
    }
}
