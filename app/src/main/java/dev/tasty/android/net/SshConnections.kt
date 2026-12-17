package dev.tasty.android.net

import androidx.annotation.WorkerThread
import dev.tasty.android.core.FileChange
import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshProfile
import dev.tasty.android.core.SshProfileException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import uniffi.tasty_net.DiscoveryFailureKind
import uniffi.tasty_net.ExecFailure
import uniffi.tasty_net.HandshakeFailure
import uniffi.tasty_net.SetupFailure
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SshInspectionRecord
import uniffi.tasty_net.SshPurposeInput
import java.lang.ref.WeakReference
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A screen that opens SSH handles through [SshConnections] and hears what happens to them. Each
 * screen instance makes a new owner object: a released owner stays gone ([SshConnections.release]),
 * and a lambda that captures nothing can be one object for every screen made at its place.
 */
fun interface SshOwner {
    /**
     * A notice for this owner. Called on any thread, never under a lock of the connections; returns
     * soon. It may release an owner or open again: a release in it does not deadlock, a released
     * owner is not registered again, and the marks of notices go by identity
     * ([SshConnections.release] has the rule).
     *
     * It may be called inside the signal hub's lock: [ReopenReason.Foreground] is told there, so
     * that a lost apply cannot come between the check and the notice. A start on the main thread
     * ([AppSignalHub.restart]) waits for that lock, so the notice must not wait for the main thread
     * (a blocking post to it, say): hand the work to it and return.
     */
    fun onNotice(notice: SshNotice)
}

/** What [SshConnections] tells the owners. */
sealed interface SshNotice {
    /** The app closed this owner's handles and stopped its attempts for [reason]. */
    data class Closed(
        val reason: CloseReason,
    ) : SshNotice

    /** The default network is gone; the handles stay until the grace time ends or a network comes. */
    data object NetworkMissing : SshNotice

    /** Opening may work again; the owner decides whether to open again, once, while it is shown. */
    data class CanReopen(
        val reason: ReopenReason,
    ) : SshNotice
}

/** Why opening may work again. */
enum class ReopenReason {
    /** The app came to the foreground. */
    Foreground,

    /** A default network appeared where there was none. */
    NetworkAppeared,

    /** The default network changed, and no other change followed within the settle time. */
    NetworkSettled,

    /** The same default network came back within the grace time after [SshNotice.NetworkMissing]. */
    NetworkReturned,
}

/** A cancel handle of one open, as [SshOpenBackend] makes it. */
interface CancelToken : AutoCloseable {
    /** Ends the open it was given to; any thread. */
    fun cancel()
}

/**
 * What [SshConnections] needs from the library and the stores, so its rules can be tested with a
 * fake. The real one is [SshOpenBackendNet]; it wraps the calls and holds no rule of its own.
 */
interface SshOpenBackend {
    /** Opens the app's entry when needed and makes the SSH folders ready ([SshReady.prepare]). */
    @WorkerThread
    fun prepare()

    /** The stored profile [id], a copy of its own, or null when there is none. */
    @WorkerThread
    fun profile(id: String): SshProfile?

    /** Registers [profile] ([SshTargets.ensure]). */
    @WorkerThread
    fun ensure(
        profile: SshProfile,
        passphrase: (keyName: String) -> CharArray?,
    ): Registered

    /** The stamp of the profile's registration now ([SshTargets.currentStamp]). */
    fun currentStamp(profileId: String): RegistrationStamp?

    /** Removes the profile's registration ([SshTargets.forget]). */
    fun forget(profileId: String): Boolean

    /** A new cancel handle for one open. */
    fun newCancel(): CancelToken

    /** Opens one interactive channel under the same prompt, profile and cancellation rules. */
    @WorkerThread
    fun openTerminal(
        alias: String,
        profileId: String,
        target: TerminalTarget,
        cancel: CancelToken,
    ): TerminalPort = error("Interactive channels are not supported by this backend")

    /** Opens an SFTP session to the registered [alias]. */
    @WorkerThread
    fun openSftp(
        alias: String,
        cancel: CancelToken,
    ): SftpPort

    /** Starts [command] on the registered [alias], with no deadline of the library's. */
    @WorkerThread
    fun openExec(
        alias: String,
        command: String,
        closeStdin: Boolean,
        cancel: CancelToken,
    ): ExecPort

    /**
     * Opens a request channel to the remote Tasty of the registered [alias]: its port discovery,
     * the tunnel and handshake v2. [name] is the peer's name in the connection list and [peerName]
     * the name of its record of trust.
     *
     * @throws HandshakeFailure when it cannot be opened.
     */
    @WorkerThread
    fun openRequest(
        alias: String,
        name: String,
        peerName: String,
        cancel: CancelToken,
    ): RequestPort

    /** The library's reading of the SSH configuration, without connecting. */
    @WorkerThread
    fun inspect(
        alias: String?,
        purpose: SshPurposeInput,
    ): SshInspectionRecord
}

/** Why an attempt ended without a handle and without a failure to show. */
enum class StopReason {
    /** The user cancelled it, here or as the attempt ahead of another. */
    UserCancel,

    /** Its owner went away. */
    OwnerGone,

    /** The app is or went to the background. */
    Background,

    /** The default network changed. */
    NetworkChanged,

    /** The default network was lost. */
    NetworkLost,

    /** Its profile is being changed or removed. */
    ProfileChanged,

    /** The profile's registration changed before the handle was handed over. */
    RegistrationChanged,

    /** No passphrase of a locked key came within the question time. */
    PassphraseTimedOut,
}

/** Why an attempt failed. The types are the libraries' own; each screen branch places them. */
sealed interface OpenFailure {
    /** The SSH connection failed; [cause] is its SSH branch. */
    data class Ssh(
        val cause: SshCause,
    ) : OpenFailure

    /** An SFTP open failure that is not about the SSH connection. */
    data class Sftp(
        val failure: SftpFailure,
    ) : OpenFailure

    /** An exec open failure that is not about the SSH connection. */
    data class Exec(
        val failure: ExecFailure,
    ) : OpenFailure

    /** The app's entry could not be opened. */
    data class Setup(
        val failure: SetupFailure,
    ) : OpenFailure

    /** The SSH folders could not be made ready. */
    data class Files(
        val failure: SshFileException,
    ) : OpenFailure

    /** The profile could not be registered. */
    data class Target(
        val failure: SshTargetException,
    ) : OpenFailure

    /** The profile file could not be read. */
    data class ProfileStore(
        val failure: SshProfileException,
    ) : OpenFailure

    /** There is no profile with the ID. */
    data object ProfileMissing : OpenFailure

    /**
     * The app signals could not start, so the app cannot follow the background; nothing is opened.
     * A start is tried again at each activity start. A [SshNotice.CanReopen] for the network
     * ([ReopenReason.NetworkReturned], [ReopenReason.NetworkAppeared]) is told whether the signals
     * run or not, so an open on it can end here: the owner takes this as a failure to try again,
     * not as a final one.
     */
    data object NoSignals : OpenFailure
}

/** How an attempt ended. */
sealed interface OpenResult<out T> {
    /** The handle (or the registration, for [SshConnections.prepareTarget]), now the owner's. */
    data class Opened<T>(
        val value: T,
    ) : OpenResult<T>

    /**
     * [registered] is the registration the failed open used, or null when it failed before the
     * registration. It can have changed since: check it with [SshConnections.isCurrent] before a
     * diagnosis uses it.
     */
    data class Failed(
        val failure: OpenFailure,
        val registered: Registered? = null,
    ) : OpenResult<Nothing>

    data class Stopped(
        val reason: StopReason,
    ) : OpenResult<Nothing>
}

/** Where an attempt is. */
sealed interface AttemptStatus {
    /** Kept while the app cleans up after a switch to the background. */
    data object Held : AttemptStatus

    /** In line; [ahead] holds the turn (null between two). */
    data class Waiting(
        val ahead: AttemptInfo?,
    ) : AttemptStatus

    /** It holds the turn and runs. */
    data object Running : AttemptStatus

    data object Done : AttemptStatus
}

/** Who an attempt is for, to show while another waits behind it. */
data class AttemptInfo(
    val number: Long,
    val owner: SshOwner,
    val profileId: String,
)

/** The answer a screen gives for the passphrase of the locked key [keyName]. */
class PassphraseRequest internal constructor(
    val keyName: String,
    private val connections: SshConnections,
) {
    // Guarded by the connections' lock.
    internal var answered = false
    internal var text: CharArray? = null
    internal var ended = false

    /** Gives [text]; it is handed on and cleared once used. Only the first answer counts. */
    fun answer(text: CharArray) = connections.answerPassphrase(this, text)

    /** Gives no passphrase: the key is not opened. */
    fun dismiss() = connections.answerPassphrase(this, null)

    override fun toString(): String = "PassphraseRequest($keyName)"
}

/** The screen that asks for the passphrase of a locked key in the app's key store. */
interface PassphraseScreen {
    /** Shows [request]; returns soon, the answer comes later. Called on the attempt's thread. */
    fun show(request: PassphraseRequest)

    /** Takes [request] away; called once for each [show], after it returned or threw. */
    fun hide(request: PassphraseRequest)
}

/** A profile change through [SshConnections]: the result of the save, as the store tells it. */
sealed interface ProfileSave {
    /** Nothing to change: the ID was not there. */
    data object Unchanged : ProfileSave

    /** The file was not replaced; the change did not happen. */
    data class NotPublished(
        val failure: Throwable,
    ) : ProfileSave

    /** The new file is in place. */
    data object Published : ProfileSave

    /** The new file is in place, but the folder could not be synced after it. */
    data class PublishedSyncFailed(
        val failure: Throwable,
    ) : ProfileSave
}

/** The stored profiles as the change boundary needs them; the real store tells the four results. */
interface ProfileStore {
    @WorkerThread
    fun rename(
        id: String,
        alias: String,
    ): ProfileSave

    @WorkerThread
    fun update(profile: SshProfile): ProfileSave

    @WorkerThread
    fun remove(id: String): ProfileSave

    /** The IDs of the profiles whose keys name [name]. */
    @WorkerThread
    fun usersOfKey(name: String): List<String>

    /** Takes [name] out of the keys of every profile in one save. */
    @WorkerThread
    fun dropKeyName(name: String): ProfileSave
}

/** The files of a stored key, as [SshConnections.deleteKey] deletes them; [SshKeys] is the real one. */
interface KeyFiles {
    /** Deletes the wrapped key [name]. */
    @WorkerThread
    fun deleteKey(name: String): KeyVault.Removal

    /** Deletes the public key file of [name]. */
    @WorkerThread
    fun deletePublicKey(name: String): FileChange
}

/** The result of [SshConnections.deleteKey]. */
sealed interface KeyDeletion {
    /** Another delete of the name runs; this one did nothing. */
    data object Busy : KeyDeletion

    /**
     * The references could not be dropped ([failure]): the profiles, the key and its public key
     * file are as they were. The key is not missing.
     */
    data class NothingChanged(
        val failure: Throwable,
    ) : KeyDeletion

    /**
     * The references were dropped ([references]), then deleting the key ([key] null) or its public
     * key file failed with [failure]. A retry reads what is left and does only that.
     */
    data class Unfinished(
        val references: ProfileSave,
        val key: KeyVault.Removal?,
        val failure: Throwable,
    ) : KeyDeletion

    /** Every step ended; each result says whether it changed anything and whether its folder synced. */
    data class Deleted(
        val references: ProfileSave,
        val key: KeyVault.Removal,
        val publicKey: FileChange,
    ) : KeyDeletion
}

/** The result of [SshConnections.removeProfile]: the save, and a failure to drop the registration. */
data class ProfileRemoval(
    val save: ProfileSave,
    val forgetFailure: Exception?,
)

/**
 * The one way the app opens SSH: every SFTP session, remote command and request channel to a remote
 * Tasty, and the registration a screen needs before it reads the configuration, go through here.
 * One object for the process, made at app start; the hub ([AppSignalHub]) tells it the app's side
 * and the network.
 *
 * One attempt at a time: the broker does not know which attempt a question belongs to and takes
 * back every question when one attempt is cancelled, so at most one attempt that can ask runs.
 * Attempts wait in line in the order they came; a waiting screen can show the attempt ahead
 * ([Attempt.status]) and cancel it ([Attempt.cancelAhead]). Calls on handles already open do not
 * wait for the line. A question callback the library made for an earlier attempt can still come
 * late while the next one runs; the question screen shows only what the question carries.
 *
 * An attempt ([openSftp], [openExec], [openRequest], [prepareTarget]) is taken in the foreground, kept while a
 * background cleanup runs (then taken by [admit], or stopped with [StopReason.Background] when the
 * cleanup ends in the background), and refused otherwise. In its turn it registers the profile
 * ([SshTargets.ensure]), opens inside [SshPromptBroker.attempt] and checks in the lock before and
 * after the library's open that it is still valid. `run` and `steps` hold the steps, their checks
 * and their order, and `SshConnectionsTest` has a test for each; a stopped attempt ends with its
 * reason ([OpenResult.Stopped]) and a failure is shown only while the attempt is still valid.
 *
 * Cancels: the user, the owner going away ([release]), the background, a network change or loss,
 * and a profile change cancel the attempts concerned. A waiting attempt only stops waiting; the
 * attempt that holds the turn also cancels its handle and takes back the questions
 * ([SshPromptBroker.withdraw]), and a passphrase wait ends with [CancellationException].
 *
 * Handles: an open session or command is given to its owner as an [SshHandle] and kept in the
 * table with its owner and profile. Closing marks it first, so it takes no new call, then ends the
 * native side ([SftpHandle], [ExecHandle] say how). The app closes them in the background, on a
 * network change or loss, when the profile is removed, and when the owner goes.
 *
 * Request channels: only opened here. A channel is given to its owner as a [RequestPort] and not
 * kept in the table, so none of the above closes it: its owner ends it ([RequestPort.finish], then
 * [RequestPort.close]) and follows the app's side itself. One that comes back after its attempt
 * stopped is ended at once, as a late handle is.
 *
 * The blocking calls ([Attempt.await], the profile changes, [inspect]) must not run on the UI thread.
 */
class SshConnections internal constructor(
    private val backend: SshOpenBackend,
    private val prompts: SshPromptBroker,
    private val turns: AttemptTurns,
    private val clock: SshPromptBroker.Clock,
    private val timer: SshTimer,
) {
    constructor(backend: SshOpenBackend, prompts: SshPromptBroker, gate: LocalNetworkGate) :
        this(backend, prompts, AttemptTurns.of(gate), SshPromptBroker.Clock.SYSTEM, SshTimer.SYSTEM)

    internal enum class Purpose { Sftp, Exec, Request, Prepare, Terminal }

    /** One attempt; its fields are guarded by [lock] unless noted. */
    internal inner class Entry(
        val number: Long,
        val owner: SshOwner,
        val profileId: String,
        val purpose: Purpose,
        val command: String,
        val limit: Duration?,
        val closeStdin: Boolean,
        val cancel: CancelToken,
        val terminal: TerminalTarget?,
    ) {
        var held = false
        var stop: StopReason? = null
        var timedOut = false
        var started = false
        var done = false
        var result: OpenResult<Any>? = null
        val status = MutableStateFlow<AttemptStatus>(AttemptStatus.Waiting(null))

        @Volatile var ensureNanos = -1L

        val info get() = AttemptInfo(number, owner, profileId)
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // Guarded by lock.
    private var nextNumber = 0L
    private val attempts = ArrayList<Entry>()
    private var turn: Entry? = null
    private var foreground = false
    private var cleaning = false
    private var signalsMissing = false
    private val changing = HashMap<String, Int>()

    // By identity, as the handles and attempts are matched to their owners: two owners that are
    // equal are still two.
    private val owners = ArrayList<SshOwner>()

    // The owners released, weakly so that a released screen can still go: none is registered again.
    private val gone = ArrayList<WeakReference<SshOwner>>()

    // The owners a notice is being told to, with the thread that tells it; release waits for them.
    private val telling = ArrayList<Pair<SshOwner, Thread>>()
    private val handles = ArrayList<SshHandle>()

    // For tests: how many times a thread began to wait in line, for a notice a release waits for,
    // and for a passphrase. Guarded by lock.
    private var lineWaitCount = 0L
    private var releaseWaitCount = 0L
    private var passphraseWaitCount = 0L

    /** The screen for passphrases; with none, a locked key is not opened. */
    @Volatile var passphraseScreen: PassphraseScreen? = null

    /** Runs right after a hand-over, before the attempt ends; tests use it to cancel in between. */
    @Volatile internal var onHandOver: () -> Unit = {}

    /** Runs right after an admission left the lock; tests use it to cancel in between. */
    @Volatile internal var onAdmitted: () -> Unit = {}

    /** An attempt in the table. */
    inner class Attempt<T> internal constructor(
        private val entry: Entry,
    ) {
        val info: AttemptInfo get() = entry.info

        /** Where it is; it changes on any thread. */
        val status: StateFlow<AttemptStatus> = entry.status.asStateFlow()

        /** How long its registration took, in nanoseconds, once known; -1 before. */
        val ensureNanos: Long get() = entry.ensureNanos

        /**
         * Cancels it as the user. Once a cleanup began, an attempt it concerns (one not held) is
         * left to the cleanup, which stops it for the background after the broker and the gate;
         * an attempt held during the cleanup is cancelled as the user.
         */
        fun cancel() =
            lock.withLock {
                if (claimedByCleanupLocked(entry)) return@withLock
                cancelLocked(entry, StopReason.UserCancel)
            }

        /**
         * Cancels the attempt that holds the turn, when it is still [ahead] (the one this attempt's
         * status showed) and this attempt has neither ended nor been stopped, also by a cleanup
         * that began. A stale [ahead] cancels nothing.
         */
        fun cancelAhead(ahead: AttemptInfo) =
            lock.withLock {
                val running = turn
                if (!entry.done &&
                    stopLocked(entry) == null &&
                    running != null &&
                    running !== entry &&
                    running.number == ahead.number
                ) {
                    cancelLocked(running, StopReason.UserCancel)
                }
            }

        /** Runs the attempt on the calling thread and returns how it ended. Call it once. */
        @WorkerThread
        fun await(): OpenResult<T> {
            @Suppress("UNCHECKED_CAST")
            return run(entry) as OpenResult<T>
        }
    }

    fun openTerminal(
        owner: SshOwner,
        profileId: String,
        target: TerminalTarget,
    ): Attempt<TerminalHandle> = Attempt(admit(owner, profileId, Purpose.Terminal, "", null, false, target))

    /** Starts an attempt to open an SFTP session to the profile [profileId] for [owner]. */
    fun openSftp(
        owner: SshOwner,
        profileId: String,
    ): Attempt<SftpHandle> = Attempt(admit(owner, profileId, Purpose.Sftp, "", null, true))

    /**
     * Starts an attempt to run [command] on the profile [profileId] for [owner]. The library sets
     * no deadline; the app stops the command with [AppStopReason.AppTimeout] once it ran for
     * [limit] after it opened. The caller picks the limit for its kind of command and gives the
     * reason where it calls.
     */
    fun openExec(
        owner: SshOwner,
        profileId: String,
        command: String,
        limit: Duration,
        closeStdin: Boolean = true,
    ): Attempt<ExecHandle> = Attempt(admit(owner, profileId, Purpose.Exec, command, limit, closeStdin))

    /**
     * Starts an attempt to open a request channel to the remote Tasty of the profile [profileId]
     * for [owner]. The channel trusts the remote under the profile's ID and is named by its alias.
     * When the record discovery ran on the remote host and found no connection record it could
     * read, the profile's bare-port target ([Registered.portOnlyAlias]) is asked once, so a Tasty
     * that publishes only its port ends as too old ([HandshakeFailure.PeerTooOld]). A failure is
     * [OpenFailure.Ssh] with the cause of the [HandshakeFailure].
     *
     * The channel is the owner's from the hand-over: this object does not close it.
     */
    fun openRequest(
        owner: SshOwner,
        profileId: String,
    ): Attempt<RequestPort> = Attempt(admit(owner, profileId, Purpose.Request, "", null, true))

    /** Starts an attempt that registers the profile [profileId] and stops before the library opens. */
    fun prepareTarget(
        owner: SshOwner,
        profileId: String,
    ): Attempt<Registered> = Attempt(admit(owner, profileId, Purpose.Prepare, "", null, true))

    /** The library's reading of the configuration for [alias] (null: no target) and [purpose]. */
    @WorkerThread
    fun inspect(
        alias: String?,
        purpose: SshPurposeInput,
    ): SshInspectionRecord = backend.inspect(alias, purpose)

    /** Takes the attempt into the table, held during a cleanup, or refuses it. */
    private fun admit(
        owner: SshOwner,
        profileId: String,
        purpose: Purpose,
        command: String,
        limit: Duration?,
        closeStdin: Boolean,
        terminal: TerminalTarget? = null,
    ): Entry {
        val cancel = backend.newCancel()
        // Decided in the lock: once the admission leaves it, a cancel of the attempt closes the handle.
        var refusedNow = false
        return lock
            .withLock {
                val released = goneLocked(owner)
                if (!released && owners.none { it === owner }) owners += owner
                val entry = Entry(++nextNumber, owner, profileId, purpose, command, limit, closeStdin, cancel, terminal)
                // A change of the profile under way refuses before the cleanup could keep it.
                val refused: OpenResult<Any>? =
                    when {
                        released -> OpenResult.Stopped(StopReason.OwnerGone)
                        signalsMissing -> OpenResult.Failed(OpenFailure.NoSignals)
                        profileId in changing -> OpenResult.Stopped(StopReason.ProfileChanged)
                        cleaning -> null.also { entry.held = true }
                        !foreground -> OpenResult.Stopped(StopReason.Background)
                        else -> null
                    }
                if (refused == null) {
                    attempts += entry
                    entry.status.value = if (entry.held) AttemptStatus.Held else AttemptStatus.Waiting(turn?.info)
                } else {
                    entry.result = refused
                    entry.done = true
                    entry.status.value = AttemptStatus.Done
                    refusedNow = true
                }
                entry
            }.also {
                onAdmitted()
                if (refusedNow) closeQuietly(cancel)
            }
    }

    private fun run(entry: Entry): OpenResult<Any> {
        lock.withLock {
            entry.result?.let { return it }
            check(!entry.started) { "an attempt runs once" }
            entry.started = true
        }
        try {
            // The turn.
            lock.withLock {
                while (true) {
                    entry.stop?.let { return OpenResult.Stopped(it) }
                    // A cleanup began while it waited: it does not start.
                    if (!entry.held && !foreground) return OpenResult.Stopped(StopReason.Background)
                    if (!entry.held && turn == null && attempts.firstOrNull { !it.held } === entry) break
                    lineWaitCount++
                    changed.await()
                }
                turn = entry
                turns.begin()
                entry.status.value = AttemptStatus.Running
                for (other in attempts) {
                    if (other !== entry &&
                        !other.held
                    ) {
                        other.status.value = AttemptStatus.Waiting(entry.info)
                    }
                }
            }
            return try {
                steps(entry)
            } catch (_: CancellationException) {
                lock.withLock {
                    OpenResult.Stopped(
                        stopLocked(entry)
                            ?: if (entry.timedOut) StopReason.PassphraseTimedOut else StopReason.UserCancel,
                    )
                }
            }
        } finally {
            lock.withLock {
                attempts.remove(entry)
                if (turn === entry) {
                    // Before the turn is free: the next attempt's checks come after this end.
                    turns.end()
                    turn = null
                }
                entry.done = true
                entry.status.value = AttemptStatus.Done
                for (other in attempts) {
                    if (!other.held && other !== turn) other.status.value = AttemptStatus.Waiting(turn?.info)
                }
                changed.signalAll()
            }
            closeQuietly(entry.cancel)
        }
    }

    /** Steps 2 to 7, on the thread of the attempt that holds the turn. */
    private fun steps(entry: Entry): OpenResult<Any> {
        stopped(entry)?.let { return it }
        try {
            backend.prepare()
        } catch (e: SetupFailure) {
            return failed(entry, OpenFailure.Setup(e))
        } catch (e: SshFileException) {
            return failed(entry, OpenFailure.Files(e))
        }
        stopped(entry)?.let { return it }
        val profile =
            try {
                backend.profile(entry.profileId)
            } catch (e: SshProfileException) {
                return failed(entry, OpenFailure.ProfileStore(e))
            } ?: return failed(entry, OpenFailure.ProfileMissing)
        // A stop that came while the profile was read: nothing is registered for it.
        stopped(entry)?.let { return it }
        val started = clock.nanoTime()
        val registered =
            try {
                backend.ensure(profile) { askPassphrase(entry, it) }
            } catch (e: SshTargetException) {
                return failed(entry, OpenFailure.Target(e))
            }
        entry.ensureNanos = clock.nanoTime() - started
        // The check before the library opens.
        lock.withLock {
            entry.stop?.let { return OpenResult.Stopped(it) }
            if (!foreground) return OpenResult.Stopped(StopReason.Background)
            if (entry.profileId in changing) return OpenResult.Stopped(StopReason.ProfileChanged)
            if (backend.currentStamp(entry.profileId) !== registered.stamp) {
                return OpenResult.Stopped(StopReason.RegistrationChanged)
            }
            if (entry.purpose == Purpose.Prepare) return OpenResult.Opened(registered)
        }
        if (entry.purpose == Purpose.Request) return requestSteps(entry, registered)
        // The library opens.
        val handle: SshHandle =
            try {
                prompts.attempt {
                    when (entry.purpose) {
                        Purpose.Terminal -> {
                            val port =
                                withDiscovery(entry, registered) { alias ->
                                    backend.openTerminal(
                                        alias,
                                        entry.profileId,
                                        checkNotNull(entry.terminal),
                                        entry.cancel,
                                    )
                                }
                            TerminalHandle(entry.owner, entry.profileId, port, table)
                        }

                        Purpose.Exec -> {
                            val port = backend.openExec(registered.alias, entry.command, entry.closeStdin, entry.cancel)
                            // The command runs from here: its limit starts now, before the checks that
                            // can hold up the hand-over.
                            ExecHandle(entry.owner, entry.profileId, port, table).also { exec ->
                                try {
                                    exec.startLimit(timer, checkNotNull(entry.limit))
                                } catch (e: Throwable) {
                                    // A command whose limit cannot start is not handed over.
                                    exec.markClosing(CloseReason.Late)
                                    exec.releaseOnce()
                                    throw e
                                }
                            }
                        }

                        Purpose.Sftp -> {
                            SftpHandle(
                                entry.owner,
                                entry.profileId,
                                backend.openSftp(registered.alias, entry.cancel),
                                table,
                            )
                        }

                        Purpose.Request, Purpose.Prepare -> {
                            error("the ${entry.purpose} attempt opens no handle")
                        }
                    }
                }
            } catch (e: SftpFailure) {
                return failedOpen(entry, registered, sshCause(e)?.let { OpenFailure.Ssh(it) } ?: OpenFailure.Sftp(e))
            } catch (e: HandshakeFailure) {
                return failedOpen(entry, registered, OpenFailure.Ssh(sshCause(e)))
            } catch (e: ExecFailure) {
                return failedOpen(entry, registered, sshCause(e)?.let { OpenFailure.Ssh(it) } ?: OpenFailure.Exec(e))
            }
        // The check before the hand-over. Until the hand-over the handle is this attempt's: a check
        // that throws frees it, its port and its limit, before the failure goes on.
        val late =
            try {
                handOver(entry, registered, handle)
            } catch (e: Throwable) {
                handle.markClosing(CloseReason.Late)
                handle.releaseOnce()
                throw e
            }
        if (late == null) {
            onHandOver()
            return OpenResult.Opened(handle)
        }
        handle.releaseOnce()
        return OpenResult.Stopped(late)
    }

    /**
     * The library opens a request channel, then the check before the hand-over, which gives the
     * channel to the owner without keeping it in the table. Until the hand-over the channel is this
     * attempt's: a late one, or one whose check throws, is ended here.
     */
    private fun requestSteps(
        entry: Entry,
        registered: Registered,
    ): OpenResult<Any> {
        val port =
            try {
                prompts.attempt {
                    withDiscovery(entry, registered) { alias ->
                        backend.openRequest(alias, registered.alias, entry.profileId, entry.cancel)
                    }
                }
            } catch (e: HandshakeFailure) {
                return failedOpen(entry, registered, OpenFailure.Ssh(sshCause(e)))
            }
        val late =
            try {
                lock.withLock {
                    lateLocked(entry, registered).also {
                        if (it == null) {
                            attempts.remove(entry)
                            entry.done = true
                        }
                    }
                }
            } catch (e: Throwable) {
                endQuietly(port)
                throw e
            }
        if (late == null) {
            onHandOver()
            return OpenResult.Opened(port)
        }
        endQuietly(port)
        return OpenResult.Stopped(late)
    }

    /**
     * Opens through the profile's target, and once through its bare-port target when the record
     * discovery found no record ([PORT_FALLBACK]), unless the attempt stopped meanwhile. The
     * failure of the second open is the one given, as the desktop Tasty gives the last lookup's.
     */
    private fun <T> withDiscovery(
        entry: Entry,
        registered: Registered,
        open: (String) -> T,
    ): T {
        try {
            return open(registered.alias)
        } catch (e: HandshakeFailure.Discovery) {
            val barePort = registered.portOnlyAlias
            if (barePort == null || e.kind !in PORT_FALLBACK) throw e
            if (lock.withLock { stopLocked(entry) } != null) throw e
            return open(barePort)
        }
    }

    /** Why the hand-over of [entry] is late, or null when it may go; in [lock]. */
    private fun lateLocked(
        entry: Entry,
        registered: Registered,
    ): StopReason? =
        entry.stop
            ?: StopReason.Background.takeIf { !foreground }
            ?: StopReason.ProfileChanged.takeIf { entry.profileId in changing }
            ?: StopReason.RegistrationChanged.takeIf {
                backend.currentStamp(entry.profileId) !== registered.stamp
            }

    /** Ends a request channel this object still holds; one failing step does not skip the other. */
    private fun endQuietly(port: RequestPort) {
        try {
            port.finish()
        } catch (_: Throwable) {
            // The channel ended already.
        }
        try {
            port.close()
        } catch (_: Throwable) {
            // Freed already.
        }
    }

    /** Hands [handle] over in the lock and returns null, or marks it late and returns why. */
    private fun handOver(
        entry: Entry,
        registered: Registered,
        handle: SshHandle,
    ): StopReason? =
        lock.withLock {
            val reason = lateLocked(entry, registered)
            if (reason == null) {
                attempts.remove(entry)
                handles += handle
                // Handed over: a cancel from now on must not reach the cancel handle, which an
                // open command still follows.
                entry.done = true
                null
            } else {
                handle.markClosing(CloseReason.Late)
                reason
            }
        }

    /**
     * Why [entry] stops now: its own stop, or the background once a cleanup began (the cancel of
     * the cleanup comes later, after the broker and the gate); null when it goes on. In [lock].
     */
    private fun stopLocked(entry: Entry): StopReason? = entry.stop ?: StopReason.Background.takeIf { !foreground }

    /** The failure to show, or the attempt's stop reason when it was stopped. */
    private fun failed(
        entry: Entry,
        failure: OpenFailure,
    ): OpenResult<Any> =
        lock.withLock { stopLocked(entry)?.let { OpenResult.Stopped(it) } ?: OpenResult.Failed(failure) }

    /**
     * The failure of the library's open, with the registration it used, unless the attempt was
     * cancelled or the registration changed meanwhile (an old key's failure is not shown).
     */
    private fun failedOpen(
        entry: Entry,
        registered: Registered,
        failure: OpenFailure,
    ): OpenResult<Any> {
        lock.withLock {
            stopLocked(entry)?.let { return OpenResult.Stopped(it) }
            if (backend.currentStamp(entry.profileId) !== registered.stamp) {
                return OpenResult.Stopped(StopReason.RegistrationChanged)
            }
            return OpenResult.Failed(failure, registered)
        }
    }

    /**
     * Whether [registered] is still the registration of the profile [profileId]; a failure's
     * registration ([OpenResult.Failed.registered]) can have changed after the attempt ended.
     */
    fun isCurrent(
        profileId: String,
        registered: Registered,
    ): Boolean = backend.currentStamp(profileId) === registered.stamp

    private fun stopped(entry: Entry): OpenResult<Any>? =
        lock.withLock {
            stopLocked(entry)?.let { OpenResult.Stopped(it) }
        }

    /** Cancels [entry] for [reason] (the first reason counts); in [lock]. */
    private fun cancelLocked(
        entry: Entry,
        reason: StopReason,
    ) {
        if (entry.done) return
        if (entry.stop == null) entry.stop = reason
        if (!entry.started) {
            // No thread runs it, so nothing else would take it out of the line.
            attempts.remove(entry)
            entry.result = OpenResult.Stopped(checkNotNull(entry.stop))
            entry.done = true
            entry.status.value = AttemptStatus.Done
            closeQuietly(entry.cancel)
        } else if (turn === entry) {
            try {
                entry.cancel.cancel()
            } catch (_: Exception) {
                // A cancel handle already closed: the open ended.
            }
            prompts.withdraw()
        }
        changed.signalAll()
    }

    /** The passphrase of [keyName] for [entry], asked on the screen; see [SshTargets.ensure]. */
    private fun askPassphrase(
        entry: Entry,
        keyName: String,
    ): CharArray? {
        // Before the screen is looked at: with no screen the key is not opened, unless it stopped.
        lock.withLock { stopLocked(entry)?.let { throw CancellationException("attempt stopped: $it") } }
        val screen = passphraseScreen ?: return null
        val request = PassphraseRequest(keyName, this)
        val deadline = clock.nanoTime() + prompts.timeout.toNanos()
        try {
            val shown =
                try {
                    screen.show(request)
                    true
                } catch (_: Exception) {
                    false
                }
            lock.withLock {
                if (!shown) {
                    // A screen that cannot show the request gives no passphrase, unless the attempt
                    // stopped or the time ended meanwhile: those win, as over an answer.
                    stopLocked(entry)?.let { throw CancellationException("attempt stopped: $it") }
                    if (deadline - clock.nanoTime() <= 0) {
                        entry.timedOut = true
                        throw CancellationException("no passphrase in time")
                    }
                    return null
                }
                // The stop and the time are looked at before the answer, also an answer that came
                // before this thread looked: a cancel or the end of the time wins over it.
                while (true) {
                    stopLocked(entry)?.let { throw CancellationException("attempt stopped: $it") }
                    val left = deadline - clock.nanoTime()
                    if (left <= 0) {
                        entry.timedOut = true
                        throw CancellationException("no passphrase in time")
                    }
                    if (request.answered) break
                    passphraseWaitCount++
                    changed.awaitNanos(minOf(left, MAX_WAIT_SLICE))
                }
                val text = request.text
                request.text = null
                return text
            }
        } finally {
            lock.withLock {
                request.ended = true
                request.text?.fill('\u0000')
                request.text = null
            }
            try {
                screen.hide(request)
            } catch (_: Exception) {
                // The screen goes anyway.
            }
        }
    }

    internal fun answerPassphrase(
        request: PassphraseRequest,
        text: CharArray?,
    ) {
        lock.withLock {
            if (request.answered || request.ended) {
                text?.fill('\u0000')
                return
            }
            request.answered = true
            request.text = text
            changed.signalAll()
        }
    }

    /** Closes [handle] for [reason] (or waits for the close under way) and takes it out of the table. */
    internal val table =
        object : HandleTable {
            override fun close(
                handle: SshHandle,
                reason: CloseReason,
            ) {
                handle.markClosing(reason)
                releaseAll(listOf(handle))
            }
        }

    /**
     * The owner [owner] is done: its attempts stop, its handles close, and it hears nothing more.
     * The rule of notices and releases:
     * - A release inside a notice waits for no other notice, so it cannot deadlock. Outside a
     *   notice it returns once the notices other threads are telling [owner] have ended.
     * - A released owner is never registered again: a later open of it stops with
     *   [StopReason.OwnerGone], and it hears no new notice. A notice another thread had already
     *   begun to tell it can still arrive after a release made inside a notice.
     * - A notice must not wait for another thread's release to complete: that release can be
     *   waiting for this notice.
     * - Owners are told apart by identity, also in the marks of the notices under way.
     */
    @WorkerThread
    fun release(owner: SshOwner) {
        val closing =
            lock.withLock {
                owners.removeAll { it === owner }
                if (!goneLocked(owner)) gone += WeakReference(owner)
                for (entry in attempts.toList()) if (entry.owner === owner) cancelLocked(entry, StopReason.OwnerGone)
                val me = Thread.currentThread()
                // Inside a notice it waits for none: two notices could wait for each other.
                val inNotice = telling.any { it.second === me }
                while (!inNotice && telling.any { it.first === owner && it.second !== me }) {
                    releaseWaitCount++
                    changed.awaitUninterruptibly()
                }
                takeHandlesLocked(CloseReason.Owner) { it.owner === owner }
            }
        releaseAll(closing)
    }

    // The app's side, the network and the profile changes; the hub and the change boundary call these.

    /**
     * Step ① of the background: attempts that come now are kept, attempts under way are not handed
     * over, and the open handles take no new call (they are marked closing; [closeAll] releases them).
     * Returns the owners it concerns: those of the attempts under way or waiting, and of the handles
     * it marked. An attempt may end on its own before [cancelAll], and an owner may close a marked
     * handle before [closeAll], so neither of those names them all.
     */
    internal fun beginCleanup(): Set<SshOwner> =
        lock.withLock {
            cleaning = true
            foreground = false
            val concerned = ownerSet()
            for (entry in attempts) if (!entry.held && !entry.done && entry.stop == null) concerned += entry.owner
            for (handle in handles) if (handle.markClosing(CloseReason.Background)) concerned += handle.owner
            // A passphrase wait looks again.
            changed.signalAll()
            concerned
        }

    /** Stops every attempt for [reason]; returns the owners of the attempts it stopped. */
    internal fun cancelAll(reason: StopReason): Set<SshOwner> =
        lock.withLock {
            val stopped = ownerSet()
            for (entry in attempts.toList()) {
                if (entry.held || entry.done || entry.stop != null) continue
                cancelLocked(entry, reason)
                stopped += entry.owner
            }
            stopped
        }

    /**
     * Closes every handle for [reason], and waits for the closes already under way; returns the
     * owners whose handles were closed for [reason].
     */
    @WorkerThread
    internal fun closeAll(reason: CloseReason): Set<SshOwner> {
        val closing = lock.withLock { takeHandlesLocked(reason) { true } }
        releaseAll(closing)
        return ownersClosedFor(closing, reason)
    }

    /**
     * The end of a cleanup: when the app will be in the foreground next ([nextForeground]) attempts
     * are still kept until [admit]; otherwise the kept ones end in the background.
     */
    internal fun endCleanup(nextForeground: Boolean) =
        lock.withLock {
            if (!nextForeground) {
                cleaning = false
                for (entry in attempts.toList()) {
                    if (!entry.held) continue
                    entry.held = false
                    cancelLocked(entry, StopReason.Background)
                }
            }
            changed.signalAll()
        }

    /** Whether the app is in the foreground ([admit]) and not gone to the background since. */
    val inForeground: Boolean get() = lock.withLock { foreground }

    /** The foreground: attempts are taken, the kept ones too unless their profile is being changed. */
    internal fun admit() =
        lock.withLock {
            foreground = true
            cleaning = false
            for (entry in attempts.toList()) {
                if (!entry.held) continue
                entry.held = false
                if (entry.profileId in changing) {
                    cancelLocked(entry, StopReason.ProfileChanged)
                } else {
                    entry.status.value = AttemptStatus.Waiting(turn?.info)
                }
            }
            changed.signalAll()
        }

    /** Whether the app signals could not start; then no attempt is taken. */
    internal fun signalsMissing(missing: Boolean) = lock.withLock { signalsMissing = missing }

    /** Tells [notice] to every owner that is still an owner when its turn comes, outside the lock. */
    internal fun notifyOwners(notice: SshNotice) {
        val all = lock.withLock { owners.toList() }
        for (owner in all) tell(owner, notice)
    }

    /** The handles open now; for tests and the session summary. */
    val openHandles: List<SshHandle> get() = lock.withLock { handles.toList() }

    /** The attempts in the table; for tests. */
    internal val attemptCount: Int get() = lock.withLock { attempts.size }

    /** How many times an attempt began to wait in line; tests see that a thread reached that wait. */
    internal val lineWaits: Long get() = lock.withLock { lineWaitCount }

    /** How many times a release began to wait for a notice; for tests. */
    internal val releaseWaits: Long get() = lock.withLock { releaseWaitCount }

    /** How many times an attempt began to wait for a passphrase; for tests. */
    internal val passphraseWaits: Long get() = lock.withLock { passphraseWaitCount }

    /** Whether the calling thread holds the lock; tests check where a call is made from. */
    internal val lockHeld: Boolean get() = lock.isHeldByCurrentThread

    /** Renames the profile [id] through [store], with the profile marked as changing meanwhile. */
    @WorkerThread
    fun renameProfile(
        store: ProfileStore,
        id: String,
        alias: String,
    ): ProfileSave = change(id) { store.rename(id, alias) }

    /** Replaces the profile through [store], with it marked as changing meanwhile. */
    @WorkerThread
    fun updateProfile(
        store: ProfileStore,
        profile: SshProfile,
    ): ProfileSave = change(profile.id) { store.update(profile) }

    /**
     * Removes the profile [id] through [store]: its attempts stop and its handles close first.
     * When the save did not fail before publishing (published, published with a failed sync, or
     * nothing to remove), the registration is dropped too; a failure to drop it is returned, and
     * the rest goes on. The mark stays until then, so no attempt of the profile starts meanwhile.
     */
    @WorkerThread
    fun removeProfile(
        store: ProfileStore,
        id: String,
    ): ProfileRemoval {
        var forgetFailure: Exception? = null
        val save =
            change(id, removing = true) {
                store.remove(id).also { save ->
                    if (save !is ProfileSave.NotPublished) {
                        try {
                            backend.forget(id)
                        } catch (e: Exception) {
                            forgetFailure = e
                        }
                    }
                }
            }
        return ProfileRemoval(save, forgetFailure)
    }

    /**
     * Deletes the key [name] in the order that leaves no profile pointing at a later key of the
     * same name: (1) takes the name out of every profile's keys in one save ([ProfileStore.dropKeyName],
     * with those profiles marked as changing), (2) deletes the wrapped key, (3) deletes its public
     * key file. The name is marked as being deleted ([KeyNames]) from the first step to the last, so
     * meanwhile no key of the name is made or imported and no save adds it to a profile.
     *
     * Each step reads the actual state, so a retry after a failure does only what is left: a
     * step with nothing to do is [ProfileSave.Unchanged], [KeyVault.Removal.Unchanged] or
     * [FileChange.Unchanged], and raises no generation and tells no listener.
     */
    @WorkerThread
    fun deleteKey(
        store: ProfileStore,
        keys: KeyFiles,
        name: String,
    ): KeyDeletion {
        if (!KeyNames.beginDeleting(name)) return KeyDeletion.Busy
        try {
            val users =
                try {
                    store.usersOfKey(name)
                } catch (e: Exception) {
                    return KeyDeletion.NothingChanged(e)
                }
            val references = change(users, removing = false) { store.dropKeyName(name) }
            if (references is ProfileSave.NotPublished) return KeyDeletion.NothingChanged(references.failure)
            val key =
                try {
                    keys.deleteKey(name)
                } catch (e: Exception) {
                    return KeyDeletion.Unfinished(references, null, e)
                }
            val publicKey =
                try {
                    keys.deletePublicKey(name)
                } catch (e: Exception) {
                    return KeyDeletion.Unfinished(references, key, e)
                }
            return KeyDeletion.Deleted(references, key, publicKey)
        } finally {
            KeyNames.endDeleting(name)
        }
    }

    private fun change(
        id: String,
        removing: Boolean = false,
        save: () -> ProfileSave,
    ): ProfileSave = change(listOf(id), removing, save)

    /**
     * Marks [ids] as changing (no attempt of them is taken or handed over), stops their attempts
     * but those a cleanup concerns, closes their handles when [removing], runs [save], and takes
     * the marks away whatever happens.
     */
    private fun change(
        ids: Collection<String>,
        removing: Boolean,
        save: () -> ProfileSave,
    ): ProfileSave {
        // The handles this change marked: another removal of the profile may have marked some first.
        var marked: List<SshHandle> = emptyList()
        val closing =
            lock.withLock {
                for (id in ids) changing[id] = (changing[id] ?: 0) + 1
                // An attempt the cleanup concerns is left to it: it ends for the background, after
                // the broker and the gate, and the mark keeps it from being handed over meanwhile.
                for (entry in attempts.toList()) {
                    if (entry.profileId in ids && !claimedByCleanupLocked(entry)) {
                        cancelLocked(entry, StopReason.ProfileChanged)
                    }
                }
                if (removing) {
                    handles.filter { it.profileId in ids }.also { found ->
                        marked = found.filter { it.markClosing(CloseReason.ProfileRemoved) }
                    }
                } else {
                    emptyList()
                }
            }
        try {
            releaseAll(closing)
            // Told by the change that marked them, so a handle's close is told once.
            notifyEach(marked.mapTo(ownerSet()) { it.owner }, SshNotice.Closed(CloseReason.ProfileRemoved))
            return save()
        } finally {
            lock.withLock {
                for (id in ids) {
                    val left = (changing[id] ?: 1) - 1
                    if (left == 0) changing.remove(id) else changing[id] = left
                }
                changed.signalAll()
            }
        }
    }

    /**
     * Whether a cleanup that began concerns [entry]: one is under way (the side is not the
     * foreground) and the attempt was not held during it. The cleanup stops such an attempt.
     */
    private fun claimedByCleanupLocked(entry: Entry): Boolean = !entry.held && !foreground

    /** Whether the profile [id] is being changed; for tests. */
    internal fun isChanging(id: String): Boolean = lock.withLock { id in changing }

    /**
     * Marks the handles [which] closing for [reason] (a handle closing already keeps its reason)
     * and returns them; they stay in the table until [releaseAll] released them.
     */
    private fun takeHandlesLocked(
        reason: CloseReason,
        which: (SshHandle) -> Boolean,
    ): List<SshHandle> = handles.filter(which).onEach { it.markClosing(reason) }

    /** Releases each of [closing] or waits for the closer that releases it, then drops it from the table. */
    private fun releaseAll(closing: List<SshHandle>) {
        for (handle in closing) {
            try {
                handle.releaseOrAwait()
            } catch (_: Throwable) {
                // The other handles are still closed.
            }
            lock.withLock { handles.remove(handle) }
        }
    }

    private fun ownersClosedFor(
        closing: List<SshHandle>,
        reason: CloseReason,
    ): Set<SshOwner> = closing.filter { it.closedFor == reason }.mapTo(ownerSet()) { it.owner }

    /**
     * Tells [notice] to each of [owners] that is still an owner when its turn comes ([release]
     * takes an owner out), outside the lock.
     */
    internal fun notifyEach(
        owners: Set<SshOwner>,
        notice: SshNotice,
    ) {
        for (owner in owners) tell(owner, notice)
    }

    /**
     * Tells [notice] to [owner] outside the lock when it is still an owner. A [release] outside a
     * notice waits for it, so an owner released by then hears nothing more; a release inside a
     * notice does not wait.
     */
    private fun tell(
        owner: SshOwner,
        notice: SshNotice,
    ) {
        val mark = owner to Thread.currentThread()
        lock.withLock {
            if (owners.none { it === owner }) return
            telling += mark
        }
        try {
            owner.onNotice(notice)
        } catch (_: Exception) {
            // The other owners still hear it.
        } finally {
            lock.withLock {
                // This mark itself: an equal mark of an equal owner may be another notice's.
                telling.removeAt(telling.indexOfFirst { it === mark })
                changed.signalAll()
            }
        }
    }

    /** Whether [owner] was released; drops the records of owners collected meanwhile. In [lock]. */
    private fun goneLocked(owner: SshOwner): Boolean {
        gone.removeAll { it.get() == null }
        return gone.any { it.get() === owner }
    }

    private fun closeQuietly(token: CancelToken) {
        try {
            token.close()
        } catch (_: Exception) {
            // Closed already.
        }
    }

    override fun toString(): String = "SshConnections"

    private companion object {
        /** A waiting thread looks at the clock at least this often. */
        val MAX_WAIT_SLICE = TimeUnit.MILLISECONDS.toNanos(50)

        /**
         * The record discovery's failures after which the bare port is asked: the remote command
         * ran but gave no record it could read, as from a Tasty that publishes none. The desktop
         * Tasty asks again on the same two (`falls_back_to_port`); a failed or slow connection
         * would end the same again.
         */
        val PORT_FALLBACK =
            setOf(DiscoveryFailureKind.REMOTE_INSTANCE_NOT_RUNNING, DiscoveryFailureKind.PORT_PARSE_FAILED)
    }
}

/**
 * The start and end of each attempt's turn, told under the lock of [SshConnections] in the order
 * the turns pass: the local network gate takes checks only during a turn and ends the open request
 * at its end ([LocalNetworkGate.beginTurn], [LocalNetworkGate.endTurn]). The calls return soon and
 * call nothing of [SshConnections].
 */
internal interface AttemptTurns {
    fun begin()

    fun end()

    companion object {
        fun of(gate: LocalNetworkGate): AttemptTurns =
            object : AttemptTurns {
                override fun begin() = gate.beginTurn()

                override fun end() = gate.endTurn()
            }
    }
}

/** Runs a task after a delay; tests give a fake. */
internal fun interface SshTimer {
    /** Runs [task] once after [delay], on a thread of its own; the returned function cancels it. */
    fun schedule(
        delay: Duration,
        task: () -> Unit,
    ): () -> Unit

    companion object {
        /** One daemon thread for the limits of the process's commands. */
        val SYSTEM: SshTimer by lazy {
            val executor: ScheduledExecutorService =
                Executors.newSingleThreadScheduledExecutor { runnable ->
                    Thread(runnable, "tasty-ssh-limits").apply { isDaemon = true }
                }
            SshTimer { delay, task ->
                val future = executor.schedule(Runnable { task() }, saturatedNanos(delay), TimeUnit.NANOSECONDS)
                val cancel: () -> Unit = { future.cancel(false) }
                cancel
            }
        }
    }
}

/** [delay] in nanoseconds, [Long.MAX_VALUE] for a delay longer than that can hold. */
private fun saturatedNanos(delay: Duration): Long =
    try {
        delay.toNanos()
    } catch (_: ArithmeticException) {
        if (delay.isNegative) Long.MIN_VALUE else Long.MAX_VALUE
    }

/** A set of owners by identity, holding each of [parts]: two owners that are equal are still two. */
internal fun ownerSet(vararg parts: Set<SshOwner>): MutableSet<SshOwner> =
    Collections.newSetFromMap(IdentityHashMap<SshOwner, Boolean>()).apply { parts.forEach(::addAll) }

/** Where a handle asks to be closed. */
internal interface HandleTable {
    fun close(
        handle: SshHandle,
        reason: CloseReason,
    )
}
