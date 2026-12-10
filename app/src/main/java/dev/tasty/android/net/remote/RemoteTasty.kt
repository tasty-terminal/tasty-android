package dev.tasty.android.net.remote

import androidx.annotation.WorkerThread
import dev.tasty.android.net.AppSignalSource
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.ReopenReason
import dev.tasty.android.net.RequestPort
import dev.tasty.android.net.SshCause
import dev.tasty.android.net.SshConnections
import dev.tasty.android.net.SshNotice
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.StopReason
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import uniffi.tasty_net.HandshakeFailure
import uniffi.tasty_net.Rejection

/**
 * Why a request channel to a remote Tasty could not be opened, in the cases the app tells apart
 * (plan 5.8). Each case is decided by the library's types and codes, never by its texts.
 */
sealed interface OpenProblem {
    /**
     * The remote Tasty speaks only handshake v1; [evidence] says how that was found out. The app
     * does not open it again on its own ([RemoteTasty]).
     */
    data class TooOld(
        val evidence: uniffi.tasty_net.TooOld,
    ) : OpenProblem

    /**
     * The remote proved device ID [got], not the recorded [expected]. The record is unchanged;
     * only the user's [RemoteTasty.acceptNewKey] replaces it. Device IDs are public values.
     */
    data class KeyChanged(
        val expected: String,
        val got: String,
    ) : OpenProblem

    /** The remote Tasty refused the request channel: it does not take one yet. */
    data object RequestsRefused : OpenProblem

    /** Another SSH cause: no remote Tasty, signing in, the local network, the targets differ. */
    data class Ssh(
        val cause: SshCause,
    ) : OpenProblem

    /** A failure that is not about the connection: the profile, the folders, the registration. */
    data class Other(
        val failure: OpenFailure,
    ) : OpenProblem

    /** The user's re-registration of the new device ID could not be written. */
    data class KeyNotRecorded(
        val failure: Exception,
    ) : OpenProblem

    companion object {
        /**
         * The code a remote Tasty gives in the refusal's `ext` when it does not take request
         * channels. Defined by tasty as the public `REQUEST_UNSUPPORTED` in
         * `crates/tasty-attach-protocol/src/lib.rs`.
         */
        const val REQUEST_UNSUPPORTED = "request_unsupported"

        /** The case of [failure]. */
        fun of(failure: OpenFailure): OpenProblem {
            if (failure !is OpenFailure.Ssh) return Other(failure)
            val handshake =
                when (val cause = failure.cause) {
                    is SshCause.PeerUnverified -> cause.failure
                    is SshCause.PeerRejected -> cause.failure
                    else -> return Ssh(cause)
                }
            return when {
                handshake is HandshakeFailure.PeerTooOld -> {
                    TooOld(handshake.evidence)
                }

                handshake is HandshakeFailure.PeerKeyMismatch -> {
                    KeyChanged(handshake.expected, handshake.got)
                }

                handshake is HandshakeFailure.Rejected &&
                    handshake.reason is Rejection.Domain &&
                    handshake.ext == REQUEST_UNSUPPORTED -> {
                    RequestsRefused
                }

                else -> {
                    Ssh(failure.cause)
                }
            }
        }
    }
}

/** Where the link to one remote Tasty is: the open of its channel, then the overview read through it. */
sealed interface RemoteTastyState {
    /** Nothing was opened yet. */
    data object Idle : RemoteTastyState

    /** A channel is being opened. */
    data object Opening : RemoteTastyState

    /** The latest open failed. */
    data class OpenFailed(
        val problem: OpenProblem,
    ) : RemoteTastyState

    /** The latest open was stopped before it ended ([StopReason]): no failure to show. */
    data class OpenStopped(
        val reason: StopReason,
    ) : RemoteTastyState

    /** A channel was opened; [overview] is what was read through it. */
    data class Connected(
        val overview: OverviewState,
    ) : RemoteTastyState

    /**
     * The default network is gone ([SshNotice.NetworkMissing]): the channel was ended, and it is
     * opened again when a network comes back.
     */
    data object NoNetwork : RemoteTastyState
}

/** One open of a request channel, as [RequestOpener] starts it. */
interface PendingOpen {
    /** Stops it; any thread. */
    fun cancel()

    /** Runs it on the calling thread and returns how it ended. Called once. */
    @WorkerThread
    fun await(): OpenResult<RequestPort>
}

/** Opens request channels; [SshConnections] is the real one ([requestOpener]). */
interface RequestOpener {
    /** Starts an open of a request channel to the profile [profileId] for [owner]. */
    fun open(
        owner: SshOwner,
        profileId: String,
    ): PendingOpen

    /** [owner] is done: it hears no more notices. */
    @WorkerThread
    fun release(owner: SshOwner)
}

/** [SshConnections] as a [RequestOpener]. */
fun SshConnections.requestOpener(): RequestOpener {
    val connections = this
    return object : RequestOpener {
        override fun open(
            owner: SshOwner,
            profileId: String,
        ): PendingOpen {
            val attempt = connections.openRequest(owner, profileId)
            return object : PendingOpen {
                override fun cancel() = attempt.cancel()

                override fun await(): OpenResult<RequestPort> = attempt.await()
            }
        }

        override fun release(owner: SshOwner) = connections.release(owner)
    }
}

/** Replaces the recorded device ID of a remote Tasty; `PeerKeys.reregister` is the real one. */
fun interface PeerKeyChange {
    @WorkerThread
    fun reregister(
        peer: String,
        deviceId: String,
    )
}

/**
 * The link to the remote Tasty of one SSH profile: it opens a request channel through [opener],
 * hands it to its own [RemoteTastyOverview] and opens again when the overview asks
 * ([OverviewChannelSource]). [state] holds both: the open, then the overview read through the
 * channel. The overview owns each channel it was given and ends it; a channel opened for nothing
 * (one replaced or closed meanwhile) is ended here.
 *
 * When it opens:
 * - [connect]: the user asks for it. It is the only way past [OpenProblem.TooOld] and
 *   [OpenProblem.KeyChanged]: after those nothing opens on its own, since a Tasty too old for v2 is
 *   not to be asked again (the library's rule) and a changed key waits for the user's choice.
 * - [acceptNewKey]: the user takes the new device ID of [OpenProblem.KeyChanged]; it is recorded,
 *   then the channel is opened again.
 * - The overview asks for a new channel after the app came back to the foreground, once a channel
 *   was given to it ([OverviewChannelSource.reopen]).
 * - Opening may work again ([SshNotice.CanReopen]): after the foreground, when the latest open
 *   stopped or failed and either no channel was given yet (once one was, the overview opens after
 *   the foreground) or the latest open was refused for the background; after the same network
 *   came back, when the latest open stopped or failed, the network was missing, or the overview's
 *   channel ended; after a new network, whenever a channel was asked for, since the old channel
 *   may not survive the change.
 * - An open the connections refused for the background ([StopReason.Background]) is made again at
 *   once when the foreground notice came while it ran: the overview may ask for its channel after
 *   the app came back but before the connections take attempts, and the notice that they do came
 *   too early to open again by itself.
 * - [refresh] reads again through the channel, or opens again when the latest open stopped or
 *   failed, the network was missing, or the overview's channel ended.
 *
 * When the default network is gone ([SshNotice.NetworkMissing]), the channel is ended at once and
 * the state is [RemoteTastyState.NoNetwork]. The connections do not track a channel they handed
 * over, so the end of their grace reaches no notice to this owner; a channel on the lost network
 * is ended here instead, and the reopen above follows the network's return.
 *
 * Each open is numbered and a newer one, or [close], makes the older one stale: a stale open is
 * cancelled, and its channel, if it came, is ended unused. The public calls return at once; the
 * opens run on [io].
 */
class RemoteTasty(
    /** The profile whose remote Tasty this is; the channel trusts the remote under this ID. */
    val profileId: String,
    private val opener: RequestOpener,
    private val keys: PeerKeyChange,
    signals: AppSignalSource,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    makeOverview: (OverviewChannelSource) -> RemoteTastyOverview = { source ->
        RemoteTastyOverview(signals, source, scope, io = io)
    },
) {
    private sealed interface Phase {
        data object Idle : Phase

        data object Opening : Phase

        data object Open : Phase

        data class Failed(
            val problem: OpenProblem,
        ) : Phase

        data class Stopped(
            val reason: StopReason,
        ) : Phase

        data object NoNetwork : Phase
    }

    private val lock = Any()

    // Written under lock.
    private val phase = MutableStateFlow<Phase>(Phase.Idle)

    // Guarded by lock.
    private var opens = 0L
    private var pending: PendingOpen? = null
    private var given = false
    private var closed = false

    // The foreground notices heard, and their count when the current open began.
    private var foregrounds = 0L
    private var foregroundsAtOpen = 0L

    private val owner = SshOwner { onNotice(it) }

    private val overview = makeOverview { reopen() }

    /** The open and the overview, as one state. */
    val state: StateFlow<RemoteTastyState> =
        combine(phase, overview.state) { phase, overview ->
            when (phase) {
                Phase.Idle -> RemoteTastyState.Idle
                Phase.Opening -> RemoteTastyState.Opening
                Phase.Open -> RemoteTastyState.Connected(overview)
                is Phase.Failed -> RemoteTastyState.OpenFailed(phase.problem)
                is Phase.Stopped -> RemoteTastyState.OpenStopped(phase.reason)
                Phase.NoNetwork -> RemoteTastyState.NoNetwork
            }
        }.stateIn(scope, SharingStarted.Eagerly, RemoteTastyState.Idle)

    /** Opens a channel as the user asks, in place of any open under way. */
    fun connect() {
        val start = synchronized(lock) { if (closed) return else beginLocked() }
        start()
    }

    /**
     * Reads the overview again, or opens again when there is no channel to read through: the
     * latest open stopped or failed, the network was missing, or the overview's channel ended.
     */
    fun refresh() {
        val start =
            synchronized(lock) {
                if (closed || blockedLocked()) return
                when (phase.value) {
                    Phase.Open -> if (overview.needsChannel()) beginLocked() else null
                    is Phase.Failed, is Phase.Stopped, Phase.NoNetwork -> beginLocked()
                    Phase.Idle, Phase.Opening -> return
                }
            }
        if (start == null) overview.refresh() else start()
    }

    /**
     * Records [got] as the remote's device ID and opens again. It does nothing unless the latest
     * open ended with [OpenProblem.KeyChanged] for that same ID: the user confirms what was shown.
     */
    fun acceptNewKey(got: String) {
        val number =
            synchronized(lock) {
                val now = phase.value
                if (closed || now !is Phase.Failed) return
                val problem = now.problem
                if (problem !is OpenProblem.KeyChanged || problem.got != got) return
                newNumberLocked()
            }
        scope.launch(io) {
            try {
                keys.reregister(profileId, got)
            } catch (e: Exception) {
                synchronized(lock) {
                    if (isCurrentLocked(number)) phase.value = Phase.Failed(OpenProblem.KeyNotRecorded(e))
                }
                return@launch
            }
            openAndGive(number)
        }
    }

    /** Stops any open, ends the overview and its channel, and stops hearing notices. */
    fun close() {
        val stale =
            synchronized(lock) {
                if (closed) return
                closed = true
                opens++
                pending.also { pending = null }
            }
        stale?.cancel()
        overview.close()
        scope.launch(io) { opener.release(owner) }
    }

    /** Numbers a new open, cancelling the one under way, and returns its start; in [lock]. */
    private fun beginLocked(): () -> Unit {
        val number = newNumberLocked()
        return { scope.launch(io) { openAndGive(number) } }
    }

    private fun newNumberLocked(): Long {
        pending?.cancel()
        pending = null
        phase.value = Phase.Opening
        foregroundsAtOpen = foregrounds
        return ++opens
    }

    private fun isCurrentLocked(number: Long) = !closed && number == opens

    /** Whether the latest open ended in a way after which nothing opens on its own; in [lock]. */
    private fun blockedLocked(): Boolean {
        val now = phase.value as? Phase.Failed ?: return false
        return now.problem is OpenProblem.TooOld || now.problem is OpenProblem.KeyChanged
    }

    /** Opens for [number] and gives the channel to the overview, unless the open went stale. */
    @WorkerThread
    private fun openAndGive(number: Long) {
        val channel = NetRequestChannel(open(number) ?: return)
        val stale =
            synchronized(lock) {
                if (isCurrentLocked(number)) {
                    given = true
                    phase.value = Phase.Open
                    // In the lock, so a newer open cannot give its channel first and be replaced.
                    overview.connect(channel)
                    false
                } else {
                    true
                }
            }
        if (stale) channel.finish()
    }

    /** [OverviewChannelSource.reopen]: a new channel unless closed or nothing is to open on its own. */
    @WorkerThread
    private fun reopen(): OverviewChannel? {
        val number =
            synchronized(lock) {
                if (closed || blockedLocked()) return null
                newNumberLocked()
            }
        val channel = NetRequestChannel(open(number) ?: return null)
        val current =
            synchronized(lock) {
                isCurrentLocked(number).also { if (it) phase.value = Phase.Open }
            }
        if (!current) {
            channel.finish()
            return null
        }
        return channel
    }

    /**
     * Runs the open numbered [number] and returns its channel while it is current. A failure or a
     * stop of a current open becomes the state; a channel of a stale one is ended.
     */
    @WorkerThread
    private fun open(number: Long): RequestPort? {
        val attempt = opener.open(owner, profileId)
        synchronized(lock) {
            if (!isCurrentLocked(number)) {
                attempt.cancel()
                return null
            }
            pending = attempt
        }
        val result = attempt.await()
        var again: (() -> Unit)? = null
        val current =
            synchronized(lock) {
                if (pending === attempt) pending = null
                isCurrentLocked(number).also { current ->
                    if (current) {
                        // Refused before the connections took attempts again, and their foreground
                        // notice came meanwhile: that notice opened nothing, so this opens again.
                        val refusedEarly =
                            result == OpenResult.Stopped(StopReason.Background) && foregrounds != foregroundsAtOpen
                        when {
                            refusedEarly -> again = beginLocked()
                            result is OpenResult.Opened -> Unit
                            result is OpenResult.Failed -> phase.value = Phase.Failed(OpenProblem.of(result.failure))
                            result is OpenResult.Stopped -> phase.value = Phase.Stopped(result.reason)
                        }
                    }
                }
            }
        again?.let {
            it()
            return null
        }
        val port = (result as? OpenResult.Opened)?.value ?: return null
        if (!current) {
            NetRequestChannel(port).finish()
            return null
        }
        return port
    }

    private fun onNotice(notice: SshNotice) {
        when (notice) {
            SshNotice.NetworkMissing -> onNetworkMissing()
            is SshNotice.CanReopen -> onCanReopen(notice.reason)
            is SshNotice.Closed -> Unit
        }
    }

    /** Ends the channel on the lost network and shows that the network is missing. */
    private fun onNetworkMissing() {
        synchronized(lock) {
            if (closed || blockedLocked()) return
            when (phase.value) {
                Phase.Open -> {
                    phase.value = Phase.NoNetwork
                    // In the lock, so an open after it cannot give its channel first and be ended.
                    overview.drop()
                }

                is Phase.Failed, is Phase.Stopped -> {
                    phase.value = Phase.NoNetwork
                }

                // Nothing was asked for, the network is missing already, or the open under way
                // ends on its own (the connections stop it when the grace ends).
                Phase.Idle, Phase.Opening, Phase.NoNetwork -> {
                    Unit
                }
            }
        }
    }

    private fun onCanReopen(reason: ReopenReason) {
        val start =
            synchronized(lock) {
                if (reason == ReopenReason.Foreground) foregrounds++
                if (closed || blockedLocked()) return
                val now = phase.value
                val ended = now is Phase.Failed || now is Phase.Stopped || now == Phase.NoNetwork
                val again =
                    when (reason) {
                        ReopenReason.Foreground -> {
                            ended && (!given || now == Phase.Stopped(StopReason.Background))
                        }

                        ReopenReason.NetworkReturned -> {
                            ended || (now == Phase.Open && overview.needsChannel())
                        }

                        ReopenReason.NetworkAppeared, ReopenReason.NetworkSettled -> {
                            ended || now == Phase.Open
                        }
                    }
                if (!again) return
                beginLocked()
            }
        start()
    }
}

/**
 * Makes the links to remote Tastys ([RemoteTasty]) over the app's SSH connections. The app makes
 * one at its start; making a link opens nothing until its [RemoteTasty.connect].
 */
class RemoteTastyLinks(
    private val opener: RequestOpener,
    private val keys: PeerKeyChange,
    private val signals: AppSignalSource,
    private val scope: CoroutineScope,
) {
    /** A new link to the remote Tasty of the profile [profileId]; its owner closes it. */
    fun open(profileId: String): RemoteTasty = RemoteTasty(profileId, opener, keys, signals, scope)
}
