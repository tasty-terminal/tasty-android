package dev.tasty.android.net

import androidx.annotation.MainThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * The one place that applies the app signals to the question broker, the local network gate and
 * the SSH connections, in one order. Those three do not collect the signals themselves.
 *
 * The hub collects [AppSignalSource.events] before it starts the signals, since the signals keep no
 * events for later collectors. An event only says that something changed: on each one the hub asks
 * the source for the side ([AppSignalSource.current]) and the network
 * ([NetworkSignalSource.currentNetwork]) and applies the difference to what it applied before. So a
 * collector that fell behind and lost events still applies the latest state. All of it runs on one
 * thread of the hub's, one signal after another.
 *
 * The side: when the latest switch to the background is newer than the one applied, the whole
 * background stage runs, even when the app is already back in the foreground: every attempt stops,
 * every handle closes and the owners concerned hear [SshNotice.Closed] with [CloseReason.Background].
 * Attempts that come meanwhile are kept: the foreground stage takes them, and a cleanup that ends
 * in the background stops them. Then, when the app is in the foreground and that is not applied
 * yet, the foreground stage tells the broker and the gate before the connections, and every owner
 * hears [SshNotice.CanReopen] with [ReopenReason.Foreground]. `background` and `foreground` hold
 * the steps and their order, and `AppSignalHubTest` checks it.
 *
 * The network (the times come from measurements on the API 29 and 37 emulators):
 * - The network the signals found when they started is the one the app starts on, also when
 *   another one is reported before the hub ran anything. With none, the first network that appears
 *   later is new: nothing is closed, and every owner hears [SshNotice.CanReopen] with
 *   [ReopenReason.NetworkAppeared].
 * - When the network is lost, every owner hears [SshNotice.NetworkMissing] and the handles stay for
 *   [grace]. Turning Wi-Fi off reported the loss and the next network (cellular) 39 ms (API 37) and
 *   58 ms (API 29) apart, so a grace of [GRACE] lets such a switch count as one change. When the
 *   grace ends with no network, every attempt stops and every handle closes for
 *   [CloseReason.NetworkLost]; when another network comes within it, that is a change; when the
 *   same network comes back, nothing is closed and every owner hears [SshNotice.CanReopen] with
 *   [ReopenReason.NetworkReturned].
 * - When the network changes to another one, every attempt stops and every handle closes at once
 *   for [CloseReason.NetworkChanged]: an open socket may or may not survive the change, and the
 *   library is not told about it. The owners hear [SshNotice.CanReopen] with
 *   [ReopenReason.NetworkSettled] once no other change followed for [settle], unless the network
 *   is gone by then (a loss tells its own end). Turning flight mode off reported cellular, then
 *   Wi-Fi 2.968 s and 4.396 s later, so [SETTLE] waits longer than both.
 *
 * Starting: [start] runs in `Application.onCreate`. Until a start succeeded the connections take no
 * attempt (the signals are missing) and the hub tells no foreground; a foreground the start
 * replays is told once it succeeded. When the signals cannot start, the hub keeps the cause's name
 * ([startFailure]) and the signals stay missing (and the side stays the background, before any
 * switch); [restart], called in each activity start, tries again.
 */
class AppSignalHub internal constructor(
    private val signals: NetworkSignalSource,
    // Starts the signals and returns the handle of the network they started on (null: none).
    private val startSignals: () -> Long?,
    private val followers: List<(AppEvent) -> Unit>,
    private val connections: HubConnections,
    private val scheduler: HubScheduler,
    private val scope: CoroutineScope,
    private val grace: Duration,
    private val settle: Duration,
) {
    constructor(
        signals: AppSignals,
        prompts: SshPromptBroker,
        gate: LocalNetworkGate,
        connections: SshConnections,
    ) : this(
        signals,
        {
            signals.start()
            signals.networkAtStart()?.handle
        },
        listOf(prompts::follow, gate::follow),
        HubConnections.of(connections),
        HubScheduler.thread(),
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
        GRACE,
        SETTLE,
    )

    // Touched on the main thread only.
    private var collecting = false
    private var started = false

    // Set when the hub's thread took no apply of an event: the signals count as missing, and the
    // next start runs again. Set under takeLock, where the start's last task reads it.
    @Volatile private var applyLost = false

    // Held while the attempts are taken again or stopped for a lost apply, so neither comes between
    // the other's check and its change, and while the foreground is told: a loss then stops taking
    // attempts after the notice went out, never between the check and the notice. An owner returns
    // soon from a notice (SshOwner), so a start or a loss waits little for it.
    private val takeLock = Any()

    // The number of the latest start, under takeLock: only that start's last task takes attempts.
    private var startNumber = 0

    /** The class name of the latest failure of [start] or [restart]; null when the signals run. */
    @Volatile var startFailure: String? = null
        private set

    // Set on the scheduler's thread once a start took the attempts again; cleared on the main
    // thread when a start fails.
    @Volatile private var signalsRun = false

    // Touched on the scheduler's thread only: a foreground was applied while no attempt was taken,
    // and is told once they are.
    private var foregroundHeld = false

    // Touched on the scheduler's thread only.
    private var appliedBackground = 0L
    private var appliedForeground = false

    // The side the hub applied last; before any, the background the followers start in.
    private var appliedSide: AppEvent = AppEvent.Background(0)
    private var networkKnown = false
    private var appliedNetwork: Long? = null
    private var graceEnd: (() -> Unit)? = null

    // True from the NetworkMissing notice until the loss has its end told: the same network back, a
    // change, or the close after the grace. Kept apart from graceEnd, whose timer may end first.
    private var missingTold = false
    private var settleEnd: (() -> Unit)? = null

    // True when a settle found another network than the applied one and left it to an apply: an
    // apply that finds the applied network back settles anew, as the change still has no end told.
    private var settleOwed = false

    /** Starts the signals once; true when they run. */
    @MainThread
    fun start(): Boolean {
        if (started && !applyLost) return true
        if (!collecting) {
            collecting = true
            // Undispatched: the collector is subscribed when launch returns, before the signals start.
            scope.launch(start = CoroutineStart.UNDISPATCHED) { signals.events.collect { postForEvent() } }
        }
        return try {
            // Cleared before anything of the start: an apply lost from here on keeps the start's
            // last task from taking attempts, and one lost before is applied by the start's own.
            // The last task of an earlier start, still waiting on the hub's thread, takes none.
            val number =
                synchronized(takeLock) {
                    applyLost = false
                    ++startNumber
                }
            // No attempt is taken until the start succeeded, and no foreground is told before: a
            // start that fails leaves no attempt and no notice behind. The foreground the start may
            // replay is told once it succeeded (tellHeldForeground).
            connections.signalsMissing(true)
            val first = startSignals()
            // Taken here, not from the first apply: a change right after the start is a change.
            scheduler.execute { knowStart(first) }
            post()
            // The last task: it runs only when every task of the start was handed over, so the
            // attempts are taken again only by a start that succeeded, and by none whose apply of
            // an event was lost after the start began.
            scheduler.execute {
                synchronized(takeLock) {
                    if (applyLost || number != startNumber) return@execute
                    connections.signalsMissing(false)
                    signalsRun = true
                    tellHeldForeground()
                }
            }
            // Only now: a start whose tasks could not be handed to the hub's thread is tried again.
            started = true
            startFailure = null
            true
        } catch (e: Throwable) {
            started = false
            signalsRun = false
            startFailure = e.javaClass.name
            connections.signalsMissing(true)
            false
        }
    }

    /** Tries [start] again after a failure or a lost apply; does nothing while the signals run. */
    @MainThread
    fun restart(): Boolean = start()

    private fun post() = scheduler.execute(::applyNow)

    /**
     * Hands an event's apply to the hub's thread, which applies the latest state, as every apply
     * reads it. A refused apply is handed once more; when that is refused too, no attempt is taken
     * (the signals count as missing) and the next [restart] starts again, so a side the hub could
     * not apply leaves no attempt behind. Collecting goes on either way.
     */
    private fun postForEvent() {
        repeat(2) {
            try {
                post()
                return
            } catch (_: RejectedExecutionException) {
                // Handed again below, or given up.
            }
        }
        synchronized(takeLock) {
            signalsRun = false
            applyLost = true
            connections.signalsMissing(true)
        }
    }

    /**
     * Runs [task] on the hub's thread with the side the hub applied last, so a switch the hub
     * applies later comes after it; a test that set a follower's side puts it back with this.
     */
    internal fun withAppliedSide(task: (AppEvent) -> Unit) = scheduler.execute { task(appliedSide) }

    /** Applies the side, then the network, as the source reports them now. */
    private fun applyNow() {
        val side = signals.current()
        if (side.backgroundTransition > appliedBackground) {
            appliedBackground = side.backgroundTransition
            appliedForeground = false
            background(AppEvent.Background(side.backgroundTransition))
        }
        // Asked again: the stage above takes time, and the foreground may have come meanwhile.
        val now = signals.current()
        if (now.foreground && !appliedForeground && now.backgroundTransition == appliedBackground) {
            appliedForeground = true
            foreground(AppEvent.Foreground(now.transition))
        }
        network(signals.currentNetwork()?.handle)
    }

    private fun background(event: AppEvent.Background) {
        appliedSide = event
        val concerned = connections.beginCleanup()
        tellFollowers(event)
        val stopped = connections.cancelAll(StopReason.Background)
        val closed = connections.closeAll(CloseReason.Background)
        connections.notifyEach(ownerSet(concerned, stopped, closed), SshNotice.Closed(CloseReason.Background))
        connections.endCleanup(signals.current().foreground)
    }

    /**
     * Tells the broker and the gate [event], each on its own: one that throws does not keep the
     * other from hearing it, nor stop the stage, so a background still stops every attempt and
     * closes every handle.
     */
    private fun tellFollowers(event: AppEvent) {
        for (follower in followers) {
            try {
                follower(event)
            } catch (_: Exception) {
                // The stage goes on; the follower keeps the state it reached.
            }
        }
    }

    private fun foreground(event: AppEvent.Foreground) {
        appliedSide = event
        tellFollowers(event)
        connections.admit()
        // Told only once attempts are taken: an owner that opens on the notice is not refused for
        // the missing signals, and hears the notice once.
        synchronized(takeLock) {
            if (signalsRun) {
                connections.notifyOwners(SshNotice.CanReopen(ReopenReason.Foreground))
            } else {
                foregroundHeld = true
            }
        }
    }

    /** After a start succeeded, under takeLock: a foreground applied while no attempt was taken is told now. */
    private fun tellHeldForeground() {
        if (!foregroundHeld) return
        foregroundHeld = false
        if (appliedForeground) connections.notifyOwners(SshNotice.CanReopen(ReopenReason.Foreground))
    }

    /** The signals started on the network [first]; what differs now is applied as a change. */
    private fun knowStart(first: Long?) {
        if (networkKnown) return
        networkKnown = true
        appliedNetwork = first
        network(signals.currentNetwork()?.handle)
    }

    private fun network(handle: Long?) {
        // An apply before the start network is known leaves the network to knowStart.
        if (!networkKnown) return
        when {
            handle == null && appliedNetwork != null -> {
                if (graceEnd == null) {
                    missingTold = true
                    connections.notifyOwners(SshNotice.NetworkMissing)
                    graceEnd = scheduler.schedule(grace) { graceEnded() }
                }
            }

            handle == null -> {}

            handle == appliedNetwork -> {
                if (missingTold) {
                    // The same network came back within the grace: nothing was closed.
                    endGrace()
                    missingTold = false
                    settleOwed = false
                    connections.notifyOwners(SshNotice.CanReopen(ReopenReason.NetworkReturned))
                } else if (settleOwed) {
                    settleOwed = false
                    settleEnd?.invoke()
                    settleEnd = scheduler.schedule(settle) { settled() }
                }
            }

            appliedNetwork == null -> {
                endGrace()
                missingTold = false
                settleOwed = false
                appliedNetwork = handle
                connections.notifyOwners(SshNotice.CanReopen(ReopenReason.NetworkAppeared))
            }

            else -> {
                endGrace()
                missingTold = false
                settleOwed = false
                appliedNetwork = handle
                closeEverything(StopReason.NetworkChanged, CloseReason.NetworkChanged)
                settleEnd?.invoke()
                settleEnd = scheduler.schedule(settle) { settled() }
            }
        }
    }

    private fun endGrace() {
        graceEnd?.invoke()
        graceEnd = null
    }

    private fun graceEnded() {
        graceEnd = null
        if (signals.currentNetwork() != null) {
            // A network came, and its event may still be on its way: the apply decides, and the
            // same network back still tells NetworkReturned (missingTold).
            post()
            return
        }
        appliedNetwork = null
        missingTold = false
        settleOwed = false
        settleEnd?.invoke()
        settleEnd = null
        closeEverything(StopReason.NetworkLost, CloseReason.NetworkLost)
    }

    private fun settled() {
        settleEnd = null
        // A loss under way tells its own end: the same network back, or the close after the grace.
        if (graceEnd != null) return
        val now = signals.currentNetwork()
        if (now == null || now.handle != appliedNetwork) {
            // Another change or a loss came, and its event may still be on its way: that apply
            // decides, and settles anew also when the applied network is back by then.
            settleOwed = true
            post()
            return
        }
        connections.notifyOwners(SshNotice.CanReopen(ReopenReason.NetworkSettled))
    }

    private fun closeEverything(
        stop: StopReason,
        close: CloseReason,
    ) {
        val stopped = connections.cancelAll(stop)
        val closed = connections.closeAll(close)
        connections.notifyEach(ownerSet(stopped, closed), SshNotice.Closed(close))
    }

    companion object {
        /** How long a lost network keeps the handles; see the class documentation. */
        val GRACE: Duration = Duration.ofSeconds(1)

        /** How long the network stays the same before the owners hear that it settled. */
        val SETTLE: Duration = Duration.ofSeconds(5)
    }
}

/** The part of [SshConnections] the hub drives; tests give a fake. */
internal interface HubConnections {
    fun beginCleanup(): Set<SshOwner>

    fun cancelAll(reason: StopReason): Set<SshOwner>

    fun closeAll(reason: CloseReason): Set<SshOwner>

    fun endCleanup(nextForeground: Boolean)

    fun admit()

    fun signalsMissing(missing: Boolean)

    fun notifyOwners(notice: SshNotice)

    fun notifyEach(
        owners: Set<SshOwner>,
        notice: SshNotice,
    )

    companion object {
        fun of(connections: SshConnections): HubConnections =
            object : HubConnections {
                override fun beginCleanup() = connections.beginCleanup()

                override fun cancelAll(reason: StopReason) = connections.cancelAll(reason)

                override fun closeAll(reason: CloseReason) = connections.closeAll(reason)

                override fun endCleanup(nextForeground: Boolean) = connections.endCleanup(nextForeground)

                override fun admit() = connections.admit()

                override fun signalsMissing(missing: Boolean) = connections.signalsMissing(missing)

                override fun notifyOwners(notice: SshNotice) = connections.notifyOwners(notice)

                override fun notifyEach(
                    owners: Set<SshOwner>,
                    notice: SshNotice,
                ) = connections.notifyEach(owners, notice)
            }
    }
}

/** The hub's one thread and its timers; tests give one that runs on a fake clock. */
internal interface HubScheduler {
    fun execute(task: () -> Unit)

    /** Runs [task] after [delay] on the same thread; the returned function cancels it. */
    fun schedule(
        delay: Duration,
        task: () -> Unit,
    ): () -> Unit

    companion object {
        /** On a daemon thread of its own, for the process. */
        fun thread(): HubScheduler =
            on(
                Executors.newSingleThreadScheduledExecutor { runnable ->
                    Thread(runnable, "tasty-app-signals").apply { isDaemon = true }
                },
            )

        /** On [executor], which has one thread; the caller owns it and shuts it down. */
        fun on(executor: ScheduledExecutorService): HubScheduler =
            object : HubScheduler {
                override fun execute(task: () -> Unit) = executor.execute(Runnable { task() })

                override fun schedule(
                    delay: Duration,
                    task: () -> Unit,
                ): () -> Unit {
                    val future = executor.schedule(Runnable { task() }, delay.toNanos(), TimeUnit.NANOSECONDS)
                    return { future.cancel(false) }
                }
            }
    }
}
