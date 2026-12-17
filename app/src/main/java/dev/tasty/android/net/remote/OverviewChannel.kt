package dev.tasty.android.net.remote

import androidx.annotation.WorkerThread
import dev.tasty.android.net.LibraryRequestPort
import dev.tasty.android.net.RequestPort
import uniffi.tasty_net.RequestChannel
import uniffi.tasty_net.RequestFailure
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The part of a request channel that the overview reads use. The real one is [NetRequestChannel];
 * the unit tests put in a fake.
 *
 * [call] and [finish] block, so they never run on the UI thread.
 */
interface OverviewChannel {
    val instanceId: String? get() = null

    /** Whether the peer offered capability [name] in its handshake, spelled as the peer sent it. */
    fun hasCap(name: String): Boolean

    /**
     * Sends [method] with [paramsJson] and waits up to [timeout] for the answer. The timeout starts
     * once the request is written.
     */
    @WorkerThread
    fun call(
        method: String,
        paramsJson: String,
        timeout: Duration,
    ): CallResult

    /**
     * Ends the channel and releases it. Calls still running return [ChannelFailure.Closed]. It is
     * called once, by the one object that owns the channel.
     */
    @WorkerThread
    fun finish()
}

/**
 * Opens a request channel again to the remote the app remembers, when the app comes back to the
 * foreground. Opening it (SSH, the profile and its key) is the job of the code that gave the first
 * channel.
 */
fun interface OverviewChannelSource {
    /**
     * A new channel to the remembered remote, or null when there is none or it cannot be opened.
     * It reports every failure as null and throws nothing; the repository takes an exception as
     * null too, and records it as a defect.
     */
    @WorkerThread
    fun reopen(): OverviewChannel?
}

/** What a [OverviewChannel.call] returned. */
sealed interface CallResult {
    /** The `result` value of the answer as JSON text. */
    data class Ok(
        val resultJson: String,
    ) : CallResult

    data class Failed(
        val failure: ChannelFailure,
    ) : CallResult
}

/**
 * Why a call failed, one case per [RequestFailure] variant. The detail texts come from the library
 * and are kept out of the logs.
 */
sealed interface ChannelFailure {
    /** The peer answered with an error object; [errorJson] is that object as JSON text. */
    data class Remote(
        val errorJson: String,
    ) : ChannelFailure

    /** No answer within the timeout. The channel stays usable. */
    data object TimedOut : ChannelFailure

    /** The channel ended before the answer. */
    data object Closed : ChannelFailure

    /** The channel was closed before the call. */
    data object AlreadyClosed : ChannelFailure

    /** The request could not be written. */
    data class Io(
        val detail: String,
    ) : ChannelFailure

    /** The peer's answer was not a valid answer. */
    data class Protocol(
        val detail: String,
    ) : ChannelFailure

    /** The peer's answer did not fit in one frame. */
    data object ResponseTooLarge : ChannelFailure

    /** The parameters the app sent are not JSON text. */
    data class InvalidParams(
        val detail: String,
    ) : ChannelFailure

    /** A failure the library version does not know. */
    data class Other(
        val detail: String,
    ) : ChannelFailure
}

/** The app's case for a [RequestFailure] of the network bindings. */
fun RequestFailure.toChannelFailure(): ChannelFailure =
    when (this) {
        is RequestFailure.Remote -> ChannelFailure.Remote(errorJson)
        is RequestFailure.TimedOut -> ChannelFailure.TimedOut
        is RequestFailure.Closed -> ChannelFailure.Closed
        is RequestFailure.AlreadyClosed -> ChannelFailure.AlreadyClosed
        is RequestFailure.Io -> ChannelFailure.Io(detail)
        is RequestFailure.Protocol -> ChannelFailure.Protocol(detail)
        is RequestFailure.ResponseTooLarge -> ChannelFailure.ResponseTooLarge
        is RequestFailure.InvalidParams -> ChannelFailure.InvalidParams(detail)
        is RequestFailure.Other -> ChannelFailure.Other(detail)
    }

/**
 * A request channel of the network bindings, as a [RequestPort] or the generated [RequestChannel].
 * It has two ends: `finish()` ends the channel, and `close()` frees the native handle. [finish] does
 * both, in that order, so the owner has one call to make and the handle is not left to the garbage
 * collector.
 *
 * The library answers a call that starts after `finish()` with `AlreadyClosed`, but after `close()`
 * the generated object throws [IllegalStateException] instead. So this adapter remembers that it
 * was finished: a later [call] fails with [ChannelFailure.AlreadyClosed] and [hasCap] is false,
 * without a native call. A call that passed that check just before [finish] freed the handle gets
 * the same answers from the [IllegalStateException] it then meets.
 */
class NetRequestChannel(
    private val channel: RequestPort,
) : OverviewChannel {
    /** Over the generated [channel]. */
    constructor(channel: RequestChannel) : this(LibraryRequestPort(channel))

    override val instanceId = channel.instanceId()

    private val finished = AtomicBoolean(false)

    override fun hasCap(name: String): Boolean {
        if (finished.get()) return false
        return try {
            channel.hasCap(name)
        } catch (_: IllegalStateException) {
            false
        }
    }

    @WorkerThread
    override fun call(
        method: String,
        paramsJson: String,
        timeout: Duration,
    ): CallResult {
        if (finished.get()) return CallResult.Failed(ChannelFailure.AlreadyClosed)
        return try {
            CallResult.Ok(channel.call(method, paramsJson, timeout))
        } catch (e: RequestFailure) {
            CallResult.Failed(e.toChannelFailure())
        } catch (_: IllegalStateException) {
            // The handle was freed between the check above and the native call.
            CallResult.Failed(ChannelFailure.AlreadyClosed)
        }
    }

    /** Ends the channel and frees its handle. Only the first call does anything. */
    @WorkerThread
    override fun finish() {
        if (!finished.compareAndSet(false, true)) return
        try {
            channel.finish()
        } finally {
            channel.close()
        }
    }
}
