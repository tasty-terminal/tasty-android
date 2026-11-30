package dev.tasty.android.net.remote

import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import dev.tasty.android.core.RemoteErrorKind
import dev.tasty.android.net.AppEvent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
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
 * App signals ([AppEvent] from `AppSignals.events`) are followed by four rules:
 * 1. [events] is collected from the constructor on, before any channel is given, because the
 *    signals keep no past events for a late collector.
 * 2. Whether the app is in the foreground now comes from [inForeground], a query: at the start no
 *    event comes for the side the app is already on, and a collector that falls behind loses the
 *    oldest events (`AppSignals.BUFFER`). The query is asked at the start and again at every
 *    signal. A received [AppEvent.Background] is still acted on first whatever the query answers by
 *    then, because a collector that is late can take it together with the [AppEvent.Foreground]
 *    after it, when the query already says foreground for both. One return reads the list once:
 *    when a signal other than [AppEvent.Foreground] brought the app back (such a late background,
 *    or a query that says foreground at a network signal) and that started a reopen or a read, the
 *    first [AppEvent.Foreground] after it reads nothing more. A [AppEvent.Foreground] while the app
 *    stays in front reads again. An event does not say which switch it belongs to, so two orders
 *    are known limits and are not prevented. First, if the [AppEvent.Foreground] of such a return
 *    and the [AppEvent.Background] after it are both lost from the buffer (two events in a row),
 *    the [AppEvent.Foreground] of the next return only clears the mark and reads nothing. The list
 *    is read again only by a [refresh] while there is a channel, by going to the background, or
 *    by the next [AppEvent.Foreground] while the app stays in front; a network signal while the
 *    app is in front neither reads nor clears the mark. Second, an [AppEvent.Background] that the
 *    query already took into account but that is handled late (for example two network signals,
 *    then the background and the foreground, with only the first signal handled while the app was
 *    behind) opens the channel once more for the same return. If the earlier read has already
 *    given its result, the late background ends that channel and gives [OverviewState.Closed]
 *    ([ClosedCause.InBackground]), then the new channel gives [OverviewState.Loading] and is read:
 *    one more reopen and one more end, and at most one more request. If the earlier work has not
 *    run yet, the numbers of rule 4 drop it and no request is added.
 * 3. While the app is in the background no request is sent. Going to the background (a received
 *    [AppEvent.Background], or a query that says background) ends the channel with
 *    [OverviewChannel.finish] (not left to the garbage collector) and keeps its remote to open
 *    again; a channel given then is ended at once, and [refresh] does nothing. Coming back (a query
 *    that says foreground after the background) asks [source] for a new channel to the same remote
 *    and reads the list through it, once per return (rule 2).
 * 4. Every read and every reopen gets a number, and a new read, a new channel, going to the
 *    background or [close] takes the next one. A result whose number is no longer the current one
 *    is dropped, so an answer that comes back after its channel was replaced or ended never
 *    overwrites a newer state, and a channel reopened too late is ended unused.
 *
 * @param events the app signals, collected until [close].
 * @param inForeground whether the app is in the foreground now. It is asked after [events] is
 *   collected, so a switch in between is not lost, and again for every signal, from the thread
 *   that collects them.
 * @param source opens the channel again after the app comes back to the foreground.
 * @param scope collects [events] and runs the reads. Ending a channel does not depend on it.
 * @param requiredCapabilities capability names the overview must list, or the state is
 *   [OverviewState.MissingCapabilities]. The tasty contract has not named any yet.
 * @param onAppDefect records a failure that only a defect of the app can cause.
 */
class RemoteTastyOverview(
    events: Flow<AppEvent>,
    private val inForeground: () -> Boolean,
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

    // Set once a channel was given: there is a remote to open again after the background, also
    // when its channel ended on its own before that.
    private var remembered = false

    // Set when a signal other than a foreground event brought the app back and queued a reopen or
    // a read for it; the work may not have run yet, and a reopen that finds no channel reads
    // nothing. The first foreground event after it then reads nothing more (rule 2). Cleared by
    // that event and by going to the background.
    private var returnRead = false

    // Work queued by a call made while this thread held the lock, to run once it is released.
    private val waiting = ArrayDeque<Start>()

    // Rule 1: started before the constructor returns, so the signals sent after it reach it (the
    // oldest are lost only if it falls behind; rule 2 covers that).
    private val follower: Job =
        scope.launch(start = CoroutineStart.UNDISPATCHED) { events.collect { onAppEvent(it) } }

    init {
        // Rule 2: the side the app is on now, asked after collecting started.
        synchronized(lock) { foreground = inForeground() }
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

    private fun onAppEvent(event: AppEvent) {
        // Rule 2: a received background is acted on even when the query already says foreground (a
        // late collector took it with the foreground after it); the query then decides the side,
        // so a lost event is made up by the next signal. A network signal changes nothing else: a
        // new network may break the channel, and the code that opened it gives a new one.
        if (event == AppEvent.Background) toBackground()
        if (inForeground()) toForeground(readAgain = event == AppEvent.Foreground) else toBackground()
    }

    private fun toBackground() {
        val previous: OverviewChannel?
        synchronized(lock) {
            if (closed || !foreground) return
            foreground = false
            returnRead = false
            // Rule 4: an answer or a reopen still running is dropped.
            generation++
            previous = channel
            channel = null
            if (previous != null) publishLocked(OverviewState.Closed(ClosedCause.InBackground))
        }
        previous?.let(::finishLater)
        runUnlocked()
    }

    /** [readAgain]: the signal was [AppEvent.Foreground], which reads again through a channel. */
    private fun toForeground(readAgain: Boolean) {
        val start: Start? =
            synchronized(lock) {
                if (closed) return
                val wasForeground = foreground
                foreground = true
                // With a channel already there (the signals were started while in the foreground),
                // the list is read again through it. Without one, the remote is opened again only
                // when the app comes back from the background: a channel that ended while the app
                // stayed in front is given again by the code that opened it.
                val current = channel
                val returned = !wasForeground
                // First branch: a return already queued its reopen or read, and this is the first
                // foreground event after it: mostly the one that came with that return, but after
                // two lost events (rule 2) the one of a later return.
                val started =
                    when {
                        !returned && readAgain && returnRead -> null
                        current != null && (readAgain || returned) -> readLocked(current)
                        current == null && remembered && returned -> reopenLocked()
                        else -> null
                    }
                if (returned) {
                    returnRead = started != null && !readAgain
                } else if (readAgain) {
                    returnRead = false
                }
                started
            }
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
        } catch (e: Exception) {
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
            is CallResult.Ok -> listed(result.resultJson)
            is CallResult.Failed -> failed(result.failure)
        }
    }

    private fun listed(json: String): OverviewState {
        val overview = interpreter.parseOverview(json) ?: return OverviewState.Malformed(MalformedPart.Overview)
        val missing = requiredCapabilities - overview.capabilities.toSet()
        return if (missing.isEmpty()) {
            OverviewState.Listed(overview)
        } else {
            OverviewState.MissingCapabilities(missing, overview)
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

        /** The capability a peer offers when it takes requests on the channel. */
        const val NET_REQUEST = "net.request"

        /** The read-only method that returns the workspaces and server capabilities (R3). */
        const val METHOD = "workspace.overview"

        /**
         * The parameters of [METHOD]. The method takes none: the remote reads `{}` (or no params)
         * and answers other keys with -32602 (invalid params). The binding always takes parameter
         * text and refuses text that is not JSON, so the app sends the empty object.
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
