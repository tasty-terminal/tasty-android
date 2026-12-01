package dev.tasty.android.net

import androidx.annotation.WorkerThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import uniffi.tasty_net.ConnectionRecord
import uniffi.tasty_net.NetEvent
import uniffi.tasty_net.SshSessionRecord
import uniffi.tasty_net.TastyNet
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

/**
 * The one reader of the library's event stream ([TastyNet.events]); no other app code reads it, as
 * an event read is gone for every reader.
 *
 * The lists are snapshots: at the start, and after the events that came together (one read for the
 * batch), the session list is read again with `sshSessions()` when a session event came, and the
 * connection list with `connections()` when a connection event came. The events' own values are
 * never used to change a list, so an event that comes late (an older handle count after a close,
 * say) cannot bring back a state the library has left.
 *
 * Which screen lost its connection is told by that screen's own handle failure, not by this list;
 * a closed session here is a hint for screens that show the same host.
 */
class NetEvents internal constructor(
    private val source: EventSource,
    private val scope: CoroutineScope,
) {
    constructor(net: TastyNet) : this(EventSource.of(net), CoroutineScope(SupervisorJob() + Dispatchers.IO)) {
        this.net = net
    }

    /** The library object it reads, when it was made from one; tests check the app's wiring with it. */
    internal var net: TastyNet? = null
        private set

    /** What [NetEvents] reads from the library; tests give a fake. */
    internal interface EventSource {
        @WorkerThread
        fun next(timeout: Duration): NetEvent?

        fun sessions(): List<SshSessionRecord>

        fun connections(): List<ConnectionRecord>

        /** Frees the stream; no read comes after it. */
        fun close()

        companion object {
            fun of(net: TastyNet): EventSource {
                val stream = net.events()
                return object : EventSource {
                    override fun next(timeout: Duration): NetEvent? = stream.next(timeout)

                    override fun sessions(): List<SshSessionRecord> = net.sshSessions()

                    override fun connections(): List<ConnectionRecord> = net.connections()

                    override fun close() = stream.close()
                }
            }
        }
    }

    private val sessionList = MutableStateFlow<List<SshSessionRecord>>(emptyList())
    private val connectionList = MutableStateFlow<List<ConnectionRecord>>(emptyList())

    /** The SSH sessions of this process, open ones and the recently closed ones the library keeps. */
    val sessions: StateFlow<List<SshSessionRecord>> = sessionList.asStateFlow()

    /** The connections of this process. */
    val connections: StateFlow<List<ConnectionRecord>> = connectionList.asStateFlow()

    private var job: Job? = null

    /**
     * Starts the pump once; later calls return the same job. The stream is closed when the job
     * ends, also when it was cancelled before its body ran.
     */
    @Synchronized
    fun start(): Job =
        job ?: scope
            .launch {
                refresh(sessions = true, connections = true)
                while (isActive) pumpOnce(WAIT)
            }.also {
                it.invokeOnCompletion { source.close() }
                job = it
            }

    /**
     * Waits up to [timeout] for an event, then takes the events that are already there (at most
     * [BATCH]) and reads each list they concern once. False when no event came.
     */
    @WorkerThread
    internal fun pumpOnce(timeout: Duration): Boolean {
        var event = source.next(timeout) ?: return false
        var sessions = false
        var connections = false
        var taken = 0
        while (true) {
            when (event) {
                is NetEvent.SshSession -> sessions = true
                is NetEvent.Changed, is NetEvent.Removed, is NetEvent.Lagged, NetEvent.Other -> connections = true
            }
            if (++taken >= BATCH) break
            event = source.next(Duration.ZERO) ?: break
        }
        refresh(sessions, connections)
        return true
    }

    private fun refresh(
        sessions: Boolean,
        connections: Boolean,
    ) {
        if (sessions) sessionList.value = source.sessions()
        if (connections) connectionList.value = source.connections()
        snapshotCount.incrementAndGet()
    }

    private val snapshotCount = AtomicLong()

    /** How many times the pump read the lists, the start's first read included; tests see that it runs. */
    internal val snapshots: Long get() = snapshotCount.get()

    companion object {
        /** How long one read waits; the pump checks for its end between reads. */
        private val WAIT: Duration = Duration.ofSeconds(1)

        /** At most this many events share one read of the lists. */
        private const val BATCH = 256
    }
}
