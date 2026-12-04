package dev.tasty.android.net

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.MainThread
import uniffi.tasty_net.LocalNetworkCheck
import uniffi.tasty_net.SettingEntry
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Whether the local network permission applies to this app on this device, and its state. */
interface LocalNetworkPermission {
    /** Whether connections to the local network need the permission here. */
    fun required(): Boolean

    /** Whether the app holds the permission now. */
    fun granted(): Boolean
}

/**
 * The local network permission `ACCESS_LOCAL_NETWORK` of API 37: it applies on a
 * device of API 37 or later to an app whose target SDK is 37 or later (the SDK's own words, in the
 * documentation of `NsdManager`). It came in API 37, so on an older device nothing is asked.
 */
class AndroidLocalNetworkPermission(
    context: Context,
) : LocalNetworkPermission {
    private val context = context.applicationContext

    override fun required(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
            context.applicationInfo.targetSdkVersion >= Build.VERSION_CODES.CINNAMON_BUN

    override fun granted(): Boolean = context.checkSelfPermission(NAME) == PackageManager.PERMISSION_GRANTED

    companion object {
        /** `Manifest.permission.ACCESS_LOCAL_NETWORK`, spelled out: the field came in API 37. */
        const val NAME = "android.permission.ACCESS_LOCAL_NETWORK"
    }
}

/**
 * Shows the system request for the local network permission. The activity that is in front
 * implements it and [LocalNetworkGate.attach]es itself; the answer goes back through
 * [LocalNetworkGate.onRequestResult] with the same generation. Called on the main thread.
 */
fun interface LocalNetworkRequester {
    /**
     * Starts the request of [generation]. It returns at once; throwing ends the waits of that
     * request with no, also after an answer it gave. The gate calls it with its lock held, so it
     * must not wait for another thread that uses the gate, and it does not call [SshConnections]:
     * the connections end a turn at the gate in their own lock. Calling
     * [LocalNetworkGate.onRequestResult] from it is fine.
     */
    @MainThread
    fun request(generation: Long)
}

/**
 * The app's answer to the library's local network check ([LocalNetworkCheck]), for the whole
 * process: one object, made by the app at start and given to every [NetworkEntry] of the app. It
 * holds no [uniffi.tasty_net.TastyNet] and no entry.
 *
 * [allow] answers yes when the permission does not apply here or is held, no when nobody can ask,
 * and otherwise asks the requester and waits; any throwable is no. `decide` holds the cases and
 * their order, and `LocalNetworkGateTest` has a test for each.
 *
 * Requests and generations: each request the gate starts takes the next generation number. A
 * check that comes while a request is open joins it, so checks that come together are answered
 * by one request with one answer. An answer ends only the waits of the generation it names; a
 * late answer of an earlier generation is dropped (the permission state, which the next check
 * reads from the system, is all it changes).
 *
 * A finite wait on the app's side: the library does not tell the app that a check stopped
 * mattering, and a check holds one of its four places until it returns. So the gate ends the open
 * request with no at whichever comes first: the end of the connection attempt that holds the turn
 * ([endTurn], called by [SshConnections] before the next turn starts), the background ([follow]),
 * the requester going away or replaced ([detach], [attach]), or the app's own limit ([timeout],
 * the library's `embedded.local_network_check_timeout`, [useSettings]).
 * The check carries no attempt number, so a late check of an earlier attempt can join the request
 * of a later one; its answer depends only on the permission, so it is the same. A check that would
 * ask while no attempt holds the turn is no; one whose permission is held or does not apply is
 * still yes. The limit counts from the start of the request and is shared by every check that
 * joined it; a yes that comes after it is no. `LocalNetworkGateTest` has the cases.
 *
 * A requester that is made again at once (the activity turned, or took another language) hands the
 * open request on instead ([handOver]): it stays open for the next requester, which gets its
 * answer from the system with the same generation, and its limit goes on counting.
 *
 * Whether the app can close the system's request window when it ends a wait is not known; the
 * window may stay and its answer then comes as a late answer.
 */
class LocalNetworkGate internal constructor(
    private val permission: LocalNetworkPermission,
    private val mainThread: Executor,
    private val clock: SshPromptBroker.Clock,
) : LocalNetworkCheck {
    constructor(permission: LocalNetworkPermission, mainThread: Executor) :
        this(permission, mainThread, SshPromptBroker.Clock.SYSTEM)

    /** One request to the requester and the checks that wait for its answer until [deadline]. */
    private class Request(
        val generation: Long,
        val deadline: Long,
    ) {
        /** The answer; null while it is open. In [lock]. */
        var answer: Boolean? = null
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // Guarded by lock.
    private var requester: LocalNetworkRequester? = null
    private var background = true
    private var open: Request? = null
    private var generation = 0L
    private var inTurn = false

    /** A requester handed the open request on ([handOver]) and the next one has not attached yet. */
    private var handingOver = false

    /** A request that came to start while handing over; the next requester starts it. */
    private var startLater: Request? = null

    // For tests: how many times a check began to wait for a request's answer.
    private var joinCount = 0L

    /** How long one check waits for an answer. */
    @Volatile var timeout: Duration = DEFAULT_TIMEOUT

    /** The generation of the latest request; for tests and logs. */
    val latestGeneration: Long get() = lock.withLock { generation }

    /** The generation of the open request, or null; for tests. */
    internal val openGeneration: Long? get() = lock.withLock { open?.generation }

    /** How many times a check began to wait for an answer; tests see that a check joined a request. */
    internal val joins: Long get() = lock.withLock { joinCount }

    /** Whether [thread] waits to take the gate's lock; for tests. */
    internal fun waitsForLock(thread: Thread): Boolean = lock.hasQueuedThread(thread)

    /** Takes [timeout] from the library's `embedded.local_network_check_timeout` row; keeps it when unreadable. */
    fun useSettings(settings: List<SettingEntry>) {
        settings
            .firstOrNull { it.key == TIMEOUT_KEY }
            ?.let { SshPromptBroker.parseDuration(it.value) }
            ?.let { timeout = it }
    }

    override fun allow(
        host: String,
        addr: String?,
    ): Boolean =
        try {
            decide()
        } catch (_: Throwable) {
            false
        }

    private fun decide(): Boolean {
        if (!permission.required() || permission.granted()) return true
        var started: Request? = null
        val request =
            lock.withLock {
                if (background || (requester == null && !handingOver) || !inTurn) return false
                open ?: Request(++generation, clock.nanoTime() + timeout.toNanos()).also {
                    open = it
                    started = it
                }
            }
        started?.let(::startRequest)
        lock.withLock {
            if (request.answer == null) joinCount++
            try {
                while (request.answer == null) {
                    val left = request.deadline - clock.nanoTime()
                    if (left <= 0) {
                        finish(request, false)
                        break
                    }
                    changed.awaitNanos(minOf(left, MAX_WAIT_SLICE))
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                finish(request, false)
            }
            return request.answer == true
        }
    }

    /**
     * Hands [request] to the requester on the main thread, unless it ended or its deadline passed
     * meanwhile. The requester is called in [lock], so an end ([endTurn], [follow], [detach]) comes
     * either before the call, which then does not happen, or after it returned.
     */
    private fun startRequest(request: Request) {
        try {
            mainThread.execute {
                lock.withLock {
                    val current = open === request && clock.nanoTime() < request.deadline
                    val to = requester.takeIf { current }
                    if (to == null && current && handingOver) {
                        startLater = request
                    } else if (to == null) {
                        finish(request, false)
                    } else {
                        try {
                            to.request(request.generation)
                        } catch (_: Throwable) {
                            refuse(request)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            finish(request, false)
        }
    }

    /**
     * The answer of the request [generation]: whether the permission was granted. Only the open
     * request of that generation is ended; a late answer is dropped.
     */
    fun onRequestResult(
        generation: Long,
        granted: Boolean,
    ) {
        lock.withLock {
            val request = open?.takeIf { it.generation == generation } ?: return
            finish(request, granted)
        }
    }

    /** A connection attempt took the turn: checks may ask until [endTurn]. */
    internal fun beginTurn() {
        lock.withLock { inTurn = true }
    }

    /** The attempt that held the turn ended: the open request ends with no, and later checks are no. */
    internal fun endTurn() {
        lock.withLock {
            inTurn = false
            open?.let { finish(it, false) }
        }
    }

    /**
     * Takes requests from [requester], in place of the one attached before; the open request ends
     * with no, unless that one handed it on ([handOver]): then it stays open, and [requester]
     * starts it if it had not started yet.
     */
    @MainThread
    fun attach(requester: LocalNetworkRequester) {
        lock.withLock {
            val handedOn = handingOver
            handingOver = false
            val waiting = startLater
            startLater = null
            if (!handedOn) open?.let { finish(it, false) }
            this.requester = requester
            val request = open
            if (request != null && request === waiting) {
                try {
                    requester.request(request.generation)
                } catch (_: Throwable) {
                    refuse(request)
                }
            }
        }
    }

    /**
     * Detaches [requester] when it is the one attached and keeps the open request for the
     * requester that attaches next, for one that is made again at once. The request keeps its
     * generation and its limit; the background, the end of the turn and [detach] end it as ever.
     */
    @MainThread
    fun handOver(requester: LocalNetworkRequester) {
        lock.withLock {
            if (this.requester !== requester) return
            this.requester = null
            handingOver = true
        }
    }

    /** The requester attached now, or null; a test that attaches its own puts this one back. */
    internal val attachedRequester: LocalNetworkRequester? get() = lock.withLock { requester }

    /** Whether the gate follows the background now; a test that set the side checks it is back. */
    internal val inBackground: Boolean get() = lock.withLock { background }

    /** Detaches [requester] when it is the one attached; the open request ends with no. */
    @MainThread
    fun detach(requester: LocalNetworkRequester) {
        lock.withLock {
            if (this.requester !== requester) return
            this.requester = null
            handingOver = false
            startLater = null
            open?.let { finish(it, false) }
        }
    }

    /**
     * Follows the app's side: in the background no request is started, so a check that would ask
     * is no, and the open request ends with no, until the foreground. A check that needs no
     * request still passes.
     */
    fun follow(event: AppEvent) {
        when (event) {
            is AppEvent.Background -> {
                lock.withLock {
                    background = true
                    handingOver = false
                    startLater = null
                    open?.let { finish(it, false) }
                }
            }

            is AppEvent.Foreground -> {
                lock.withLock { background = false }
            }

            is AppEvent.NetworkChanged, AppEvent.NetworkLost -> {}
        }
    }

    /** Ends [request] with [answer] unless it has one; a yes that comes after its deadline is no. */
    private fun finish(
        request: Request,
        answer: Boolean,
    ) {
        lock.withLock {
            if (request.answer != null) return
            request.answer = answer && clock.nanoTime() < request.deadline
            if (open === request) open = null
            changed.signalAll()
        }
    }

    /**
     * Ends [request] with no, also when the requester answered it in the call that then threw: no
     * waiting check read that answer, as the call runs in [lock].
     */
    private fun refuse(request: Request) {
        lock.withLock {
            request.answer = false
            if (open === request) open = null
            changed.signalAll()
        }
    }

    override fun toString(): String = "LocalNetworkGate"

    companion object {
        /** The library's default of `embedded.local_network_check_timeout`, used until [useSettings]. */
        val DEFAULT_TIMEOUT: Duration = Duration.ofMinutes(5)

        /** The library's setting of the check's wait. */
        const val TIMEOUT_KEY = "embedded.local_network_check_timeout"

        /** The waiting thread looks at the clock at least this often. */
        private val MAX_WAIT_SLICE = TimeUnit.MILLISECONDS.toNanos(50)
    }
}
