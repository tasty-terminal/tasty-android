package dev.tasty.android.net

import androidx.annotation.WorkerThread
import uniffi.tasty_net.ExecEventRecord
import uniffi.tasty_net.ExecFailure
import uniffi.tasty_net.ExitRecord
import uniffi.tasty_net.SftpEntryRecord
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpMetadataRecord
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * An open SFTP session as [SshOpenBackend] gives it: the calls of the library's `SftpSession`, and
 * [close] for its native handle. Only the backend and [SftpHandle] hold one.
 */
interface SftpPort : AutoCloseable {
    fun canonicalize(path: String): String

    fun list(path: String): List<SftpEntryRecord>

    fun stat(path: String): SftpMetadataRecord

    fun lstat(path: String): SftpMetadataRecord

    fun readLink(path: String): String

    fun readAll(
        path: String,
        limit: ULong,
    ): ByteArray

    fun readAt(
        path: String,
        offset: ULong,
        len: ULong,
    ): ByteArray

    fun openRead(path: String): ReaderPort

    fun forceClose()
}

/** An open remote file as the library's `SftpReader` gives it, and [close] for its native handle. */
interface ReaderPort : AutoCloseable {
    fun read(maxLen: ULong): ByteArray

    fun readAt(
        offset: ULong,
        len: ULong,
    ): ByteArray

    fun metadata(): SftpMetadataRecord

    fun forceClose()
}

/** A running remote command as the library's `ExecChannel` gives it, and [close] for its native handle. */
interface ExecPort : AutoCloseable {
    fun next(timeout: Duration?): ExecEventRecord?

    fun wait(timeout: Duration?): ExitRecord?

    fun writeStdin(bytes: ByteArray)

    fun closeStdin()

    fun forceClose()
}

/**
 * An open request channel as [SshOpenBackend] gives it: the calls of the library's
 * `RequestChannel`. [finish] ends the channel and [close] frees its native handle; its one owner
 * calls both, in that order. After [close] every call throws [IllegalStateException].
 */
interface RequestPort : AutoCloseable {
    fun instanceId(): String? = null

    /** Whether the peer offered capability [name] in its handshake. */
    fun hasCap(name: String): Boolean

    /**
     * Sends [method] with [paramsJson] and returns the answer's `result` as JSON text.
     *
     * @throws uniffi.tasty_net.RequestFailure when the call fails.
     */
    @WorkerThread
    fun call(
        method: String,
        paramsJson: String,
        timeout: Duration,
    ): String

    /** Ends the channel; calls still running fail. */
    @WorkerThread
    fun finish()
}

/** Why the app closed a handle. */
enum class CloseReason {
    /** Its owner closed it, or the owner went away. */
    Owner,

    /** The app went to the background. */
    Background,

    /** The default network changed. */
    NetworkChanged,

    /** The default network was lost and none came back within the grace time. */
    NetworkLost,

    /** Its profile was removed. */
    ProfileRemoved,

    /** It came back after its attempt no longer held (cancelled, or the registration changed). */
    Late,

    /** The command ended and its end was read; nothing was cut. No owner hears this one. */
    Ended,
}

/** What an SFTP call of a handle returned. */
sealed interface SftpResult<out T> {
    data class Ok<T>(
        val value: T,
    ) : SftpResult<T>

    /** The library's failure; [SshCause]'s `sshCause(SftpFailure)` places its SSH part. */
    data class Failed(
        val failure: SftpFailure,
    ) : SftpResult<Nothing>

    /**
     * The app closed the handle for [reason], before the call or while it ran; whatever the call
     * returned was thrown away. No error screen: the owner was told why.
     */
    data class Closed(
        val reason: CloseReason,
    ) : SftpResult<Nothing>
}

/**
 * One handle in the table of [SshConnections]: its owner, its profile, and its state. The state
 * only moves forward: open, closing, closed. A wrapper looks at it before each call and takes no
 * new call once it is not open.
 *
 * Whoever closes it first marks it ([markClosing]); one closer runs the release ([releaseOnce]) and
 * every other closer waits for that release to end ([awaitReleased]), so a close that returns has
 * seen the native side ended.
 */
abstract class SshHandle internal constructor(
    val owner: SshOwner,
    val profileId: String,
) {
    private val closing = AtomicReference<CloseReason?>(null)
    private val releasing = AtomicBoolean(false)
    private val released = CountDownLatch(1)
    private val awaitCount = AtomicInteger()

    /** How many times a closer began to wait for another closer's release; for tests. */
    internal val releaseAwaits: Int get() = awaitCount.get()

    /** Why the app closed it, or null while it is open. */
    val closedFor: CloseReason? get() = closing.get()

    /** Marks it closing for [reason]; true for the first mark only. */
    internal fun markClosing(reason: CloseReason): Boolean = closing.compareAndSet(null, reason)

    /** Runs [release] if no one ran it yet; true for the caller that ran it. Call after [markClosing]. */
    @WorkerThread
    internal fun releaseOnce(): Boolean {
        if (!releasing.compareAndSet(false, true)) return false
        try {
            release()
        } finally {
            released.countDown()
        }
        return true
    }

    /** Waits until the release that another closer runs has ended. */
    @WorkerThread
    internal fun awaitReleased() {
        awaitCount.incrementAndGet()
        var interrupted = false
        while (true) {
            try {
                released.await()
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    /** Releases it here, or waits for the closer that does. */
    @WorkerThread
    internal fun releaseOrAwait() {
        if (!releaseOnce()) awaitReleased()
    }

    /**
     * Ends the native side, each step on its own so that one failing close does not skip the
     * others. Run once, through [releaseOnce].
     */
    @WorkerThread
    protected abstract fun release()

    /** Closes it now, as its owner. Calls that run meanwhile return [SftpResult.Closed]. */
    @WorkerThread
    abstract fun close()

    protected fun closeEach(vararg steps: () -> Unit) {
        for (step in steps) {
            try {
                step()
            } catch (_: Throwable) {
                // The next step still runs.
            }
        }
    }
}

/**
 * An SFTP session a screen got from [SshConnections.openSftp]. Its calls block on the network,
 * so they must not run on the UI thread; several can run at once. Once the app closed it (its
 * owner, the background, a network change, the profile removed) every call returns
 * [SftpResult.Closed]: a new call does not reach the library, and the result of a call that was
 * running is thrown away, also when it is a reader, which is closed at once.
 */
class SftpHandle internal constructor(
    owner: SshOwner,
    profileId: String,
    private val port: SftpPort,
    private val table: HandleTable,
) : SshHandle(owner, profileId) {
    private val readers = mutableListOf<SftpReaderHandle>()

    fun canonicalize(path: String): SftpResult<String> = call { it.canonicalize(path) }

    fun list(path: String): SftpResult<List<SftpEntryRecord>> = call { it.list(path) }

    fun stat(path: String): SftpResult<SftpMetadataRecord> = call { it.stat(path) }

    fun lstat(path: String): SftpResult<SftpMetadataRecord> = call { it.lstat(path) }

    fun readLink(path: String): SftpResult<String> = call { it.readLink(path) }

    /** At most [limit] bytes from the start; it does not tell that the file had more. */
    fun readAll(
        path: String,
        limit: ULong,
    ): SftpResult<ByteArray> = call { it.readAll(path, limit) }

    fun readAt(
        path: String,
        offset: ULong,
        len: ULong,
    ): SftpResult<ByteArray> = call { it.readAt(path, offset, len) }

    /** Opens [path] for reading; the reader closes with this session. */
    fun openRead(path: String): SftpResult<SftpReaderHandle> {
        val opened = call { it.openRead(path) }
        if (opened !is SftpResult.Ok) {
            @Suppress("UNCHECKED_CAST")
            return opened as SftpResult<SftpReaderHandle>
        }
        val reader = SftpReaderHandle(owner, profileId, opened.value, this)
        val kept =
            synchronized(readers) {
                if (closedFor == null) {
                    readers += reader
                    true
                } else {
                    false
                }
            }
        if (!kept) {
            // The session closed while the open ran: the reader is closed at once.
            closeEach({ opened.value.close() })
            return SftpResult.Closed(closedFor ?: CloseReason.Late)
        }
        return SftpResult.Ok(reader)
    }

    override fun close() = table.close(this, CloseReason.Owner)

    override fun release() {
        val open = synchronized(readers) { readers.toList().also { readers.clear() } }
        // The session first: a reader's own force close waits for a read under way.
        closeEach({ port.forceClose() })
        // A reader its owner is closing meanwhile is released by that owner; this waits for it, so
        // every reader is closed before the session.
        for (reader in open) {
            reader.markClosing(closedFor ?: CloseReason.Owner)
            closeEach({ reader.releaseOrAwait() })
        }
        closeEach({ port.close() })
    }

    internal fun forget(reader: SftpReaderHandle) {
        synchronized(readers) { readers.remove(reader) }
    }

    private inline fun <T> call(block: (SftpPort) -> T): SftpResult<T> {
        closedFor?.let { return SftpResult.Closed(it) }
        val value =
            try {
                block(port)
            } catch (e: SftpFailure) {
                return closedFor?.let { SftpResult.Closed(it) } ?: SftpResult.Failed(e)
            } catch (e: IllegalStateException) {
                // The generated object throws this once its native handle was freed.
                return SftpResult.Closed(closedFor ?: throw e)
            }
        return closedFor?.let {
            (value as? AutoCloseable)?.let { late -> closeEach({ late.close() }) }
            SftpResult.Closed(it)
        } ?: SftpResult.Ok(value)
    }
}

/** A remote file opened by [SftpHandle.openRead]. It closes with its session. */
class SftpReaderHandle internal constructor(
    owner: SshOwner,
    profileId: String,
    private val port: ReaderPort,
    private val session: SftpHandle,
) : SshHandle(owner, profileId) {
    /**
     * The next piece, one server answer at most; a short piece is not the end, an empty one for
     * a positive [maxLen] is.
     */
    fun read(maxLen: ULong): SftpResult<ByteArray> = call { it.read(maxLen) }

    /** [len] bytes from [offset], short only at the end. */
    fun readAt(
        offset: ULong,
        len: ULong,
    ): SftpResult<ByteArray> = call { it.readAt(offset, len) }

    fun metadata(): SftpResult<SftpMetadataRecord> = call { it.metadata() }

    /** Why this reader or its session was closed, or null while both are open. */
    private fun closed(): CloseReason? = closedFor ?: session.closedFor

    /**
     * Closes the file, waiting for a read under way; the session stays. The session forgets it only
     * after its release, so a session close that starts meanwhile still waits for it.
     */
    override fun close() {
        markClosing(CloseReason.Owner)
        releaseOrAwait()
        session.forget(this)
    }

    /**
     * Frees the reader. Once its session is closing, the session's force close stops a read under
     * way, so the reader's own force close (which would wait for that read) is skipped.
     */
    override fun release() {
        if (session.closedFor == null) closeEach({ port.forceClose() })
        closeEach({ port.close() })
    }

    private inline fun <T> call(block: (ReaderPort) -> T): SftpResult<T> {
        closed()?.let { return SftpResult.Closed(it) }
        val value =
            try {
                block(port)
            } catch (e: SftpFailure) {
                return closed()?.let { SftpResult.Closed(it) } ?: SftpResult.Failed(e)
            } catch (e: IllegalStateException) {
                return SftpResult.Closed(closed() ?: throw e)
            }
        return closed()?.let { SftpResult.Closed(it) } ?: SftpResult.Ok(value)
    }
}

/** Why the app stopped a command. */
enum class AppStopReason {
    /** The user cancelled it. */
    UserCancel,

    /** It ran past the app's limit for it. */
    AppTimeout,

    /** Its output passed what the screen shows. */
    DisplayLimit,
}

/** How a command ended, as the library told it. */
sealed interface ExecEnd {
    data class Exit(
        val status: ExitRecord,
    ) : ExecEnd

    data class Failed(
        val failure: ExecFailure,
    ) : ExecEnd
}

/** What [ExecHandle.next] returned. */
sealed interface ExecRead {
    /** Output or the end ([ExecEventRecord.Exit], given again on every later call). */
    data class Event(
        val event: ExecEventRecord,
    ) : ExecRead

    /** The timeout passed first; the command goes on. */
    data object Waiting : ExecRead

    /** The library's failure; it is also kept as [ExecHandle.end]. */
    data class Failed(
        val failure: ExecFailure,
    ) : ExecRead

    /** The app closed the handle for [reason]. */
    data class Closed(
        val reason: CloseReason,
    ) : ExecRead
}

/**
 * A remote command a screen got from [SshConnections.openExec]. It keeps two things apart: why
 * the app stopped it ([appStop]: none, a cancel, the app's time limit, the display limit), and
 * how the library said it ended ([end]: an exit record or a failure). A command that ended before
 * the app's stop keeps its own end, so a screen shows [end] and adds [appStop]; when [end] is
 * `Cancelled` and [appStop] is set, the stop is the reason to show.
 *
 * Reading blocks, so it must not run on the UI thread. The command's handle is freed as soon as
 * its end (the exit or a failure) was read, and at the latest when its owner closes it ([close]);
 * the library keeps the SSH session until then. Later reads give the same end again. The app
 * stops a command that runs longer than the limit its attempt gave ([SshConnections.openExec])
 * with [AppStopReason.AppTimeout].
 */
class ExecHandle internal constructor(
    owner: SshOwner,
    profileId: String,
    private val port: ExecPort,
    private val table: HandleTable,
) : SshHandle(owner, profileId) {
    private val stop = AtomicReference<AppStopReason?>(null)
    private val ended = AtomicReference<ExecEnd?>(null)
    private val limitEnd = AtomicReference<(() -> Unit)?>(null)

    /** Why the app stopped the command, or null. */
    val appStop: AppStopReason? get() = stop.get()

    /**
     * How the library said the command ended, once it was read; null before. Read in the monitor
     * the read keeps it in, so a handle marked ended already shows its end.
     */
    val end: ExecEnd? get() = synchronized(ended) { ended.get() }

    /** Runs after a read came back and was found open, before its end is kept; tests close in between. */
    @Volatile internal var afterRead: () -> Unit = {}

    /** Runs once a read marked the handle ended, before its end is kept; tests look in between. */
    @Volatile internal var onEndMarked: () -> Unit = {}

    /**
     * The next output or the end, waiting up to [timeout] (null: no limit). Once the app closed the
     * handle, also while the read ran, it returns [ExecRead.Closed]: what the read brought is
     * dropped and does not become [end].
     */
    fun next(timeout: Duration?): ExecRead {
        closedFor?.let { return closedRead(it) }
        val event: ExecEventRecord?
        try {
            event = port.next(timeout)
        } catch (e: ExecFailure) {
            closedFor?.let { return closedRead(it) }
            afterRead()
            return endWith(ExecEnd.Failed(e), ExecRead.Failed(e))
        } catch (e: IllegalStateException) {
            return closedRead(closedFor ?: throw e)
        }
        closedFor?.let { return closedRead(it) }
        afterRead()
        if (event == null) return ExecRead.Waiting
        if (event is ExecEventRecord.Exit) return endWith(ExecEnd.Exit(event.status), ExecRead.Event(event))
        return ExecRead.Event(event)
    }

    /**
     * Keeps [end] and frees the handle, then gives [read], when this read is the first to mark the
     * handle closing. When the app closed it first, also after the read came back, the end is
     * dropped and the read gives that close: who marks first decides both.
     */
    private fun endWith(
        end: ExecEnd,
        read: ExecRead,
    ): ExecRead {
        val first =
            synchronized(ended) {
                markClosing(CloseReason.Ended).also {
                    if (it) {
                        onEndMarked()
                        ended.set(end)
                    }
                }
            }
        if (!first) return closedRead(checkNotNull(closedFor))
        table.close(this, CloseReason.Ended)
        return read
    }

    /** What a read gives once the handle is closed: the end again after [CloseReason.Ended]. */
    private fun closedRead(reason: CloseReason): ExecRead =
        when (val end = synchronized(ended) { ended.get() }?.takeIf { reason == CloseReason.Ended }) {
            is ExecEnd.Exit -> ExecRead.Event(ExecEventRecord.Exit(end.status))
            is ExecEnd.Failed -> ExecRead.Failed(end.failure)
            null -> ExecRead.Closed(reason)
        }

    /** Starts the app's limit: [timer] stops the command after [limit], unless it was freed before. */
    internal fun startLimit(
        timer: SshTimer,
        limit: Duration,
    ) {
        limitEnd.set(timer.schedule(limit) { stop(AppStopReason.AppTimeout) })
        if (closedFor != null) limitEnd.getAndSet(null)?.invoke()
    }

    /**
     * Stops the command for [reason] (the first reason counts) with the library's force close;
     * the handle stays open so the end can still be read. An [IllegalStateException] of a handle
     * the app did not close is a defect and goes on.
     */
    fun stop(reason: AppStopReason) {
        if (closedFor != null) return
        stop.compareAndSet(null, reason)
        try {
            port.forceClose()
        } catch (e: IllegalStateException) {
            // Closed by the app meanwhile, or a defect.
            if (closedFor == null) throw e
        }
    }

    override fun close() = table.close(this, CloseReason.Owner)

    override fun release() {
        closeEach({ limitEnd.getAndSet(null)?.invoke() })
        // An ended command needs no force close.
        if (closedFor != CloseReason.Ended) closeEach({ port.forceClose() })
        closeEach({ port.close() })
    }
}
