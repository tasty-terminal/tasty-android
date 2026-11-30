package dev.tasty.android.net.remote

import android.util.Log
import androidx.annotation.WorkerThread
import dev.tasty.android.core.RemoteErrorKind
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.Duration

/**
 * Reads the workspaces of one remote Tasty over a request channel and keeps the outcome in
 * [state]. It does not open channels: the code that opens one hands it over with [connect].
 *
 * The repository owns the channel it was given: it alone ends it, with [OverviewChannel.finish]
 * once, when the channel is replaced, has ended or the repository is closed. Calls and ends run on
 * [io]; the public calls return at once and may come from any thread.
 *
 * Every read gets a number, and a new read, a new channel or [close] takes the next one. A result
 * whose number is no longer the current one is dropped, so an answer that comes back after its
 * channel was replaced or closed never overwrites a newer state.
 *
 * @param requiredCapabilities capability names the overview must list, or the state is
 *   [OverviewState.MissingCapabilities]. The tasty contract has not named any yet.
 * @param onAppDefect records a failure that only a defect of the app can cause.
 */
class RemoteTastyOverview(
    private val scope: CoroutineScope,
    private val interpreter: OverviewInterpreter = NativeOverviewInterpreter,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val requiredCapabilities: Set<String> = REQUIRED_CAPABILITIES,
    private val callTimeout: Duration = CALL_TIMEOUT,
    private val onAppDefect: (String) -> Unit = { Log.e(TAG, it) },
) {
    private val lock = Any()
    private val mutableState = MutableStateFlow<OverviewState>(OverviewState.Idle)

    /** The outcome of the latest read. */
    val state: StateFlow<OverviewState> = mutableState.asStateFlow()

    // Guarded by lock.
    private var channel: OverviewChannel? = null
    private var generation = 0L
    private var closed = false

    /**
     * Takes [channel] over and reads the overview through it. A channel given before is ended. Give
     * a new channel after a reconnect; the list is read again through it.
     */
    fun connect(channel: OverviewChannel) {
        val previous: OverviewChannel?
        synchronized(lock) {
            if (closed) {
                previous = channel
            } else {
                previous = this.channel
                this.channel = channel
                mutableState.value = OverviewState.Loading
                readLocked(channel)
            }
        }
        previous?.let(::finishLater)
    }

    /** Reads the overview again through the current channel. Without one it does nothing. */
    fun refresh() {
        synchronized(lock) {
            if (closed) return
            channel?.let(::readLocked)
        }
    }

    /** Ends the channel; the repository does nothing after this. */
    fun close() {
        val previous: OverviewChannel?
        synchronized(lock) {
            if (closed) return
            closed = true
            generation++
            previous = channel
            channel = null
            mutableState.value = OverviewState.Closed(ClosedCause.RepositoryClosed)
        }
        previous?.let(::finishLater)
    }

    private fun readLocked(channel: OverviewChannel) {
        val number = ++generation
        scope.launch(io) {
            val next = read(channel)
            settle(number, channel, next)
        }
    }

    @WorkerThread
    private fun read(channel: OverviewChannel): OverviewState {
        if (!channel.hasCap(NET_REQUEST)) return OverviewState.RequestsNotOffered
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
            mutableState.value = next
            // A channel that ended answers nothing more; release it.
            ended = channel.takeIf { next == OverviewState.Closed(ClosedCause.ChannelEnded) && this.channel === it }
            if (ended != null) this.channel = null
        }
        ended?.let(::finishLater)
    }

    private fun finishLater(channel: OverviewChannel) {
        scope.launch(io) { channel.finish() }
    }

    companion object {
        private const val TAG = "RemoteTastyOverview"

        /** The capability a peer offers when it takes requests on the channel. */
        const val NET_REQUEST = "net.request"

        /** The read-only method that returns the workspaces and server capabilities (R3). */
        const val METHOD = "workspace.overview"

        /**
         * The parameters of [METHOD]. The R3 answer names only the method and the reply, so the
         * call starts with an empty object; check it when tasty ships the method.
         */
        const val PARAMS = "{}"

        /**
         * How long one overview call waits for its answer. A person is waiting on the list, and the
         * answer is one small state read, so a remote that has not answered in 10 seconds is shown
         * as timed out rather than left spinning. The channel stays open and a refresh tries again.
         */
        val CALL_TIMEOUT: Duration = Duration.ofSeconds(10)

        /** The capability names the overview must list. None until the tasty contract names some. */
        val REQUIRED_CAPABILITIES: Set<String> = emptySet()
    }
}
