package dev.tasty.android.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.annotation.MainThread
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** An app lifecycle or network signal for the connection code. */
sealed interface AppEvent {
    /** The app as a whole came to the foreground, in switch number [transition] ([AppSide]). */
    data class Foreground(
        val transition: Long,
    ) : AppEvent

    /** The app as a whole went to the background, in switch number [transition] ([AppSide]). */
    data class Background(
        val transition: Long,
    ) : AppEvent

    /**
     * The default network appeared or another network became the default. [handle] tells networks
     * apart ([Network.getNetworkHandle]); nothing that identifies the user (SSID, addresses) is kept.
     */
    data class NetworkChanged(
        val handle: Long,
        val kind: NetworkKind,
    ) : AppEvent

    /** The default network was lost and no other network took its place. */
    data object NetworkLost : AppEvent
}

/** The transport of a default network. */
enum class NetworkKind { Wifi, Cellular, Other }

/**
 * The side the app is on, as [AppSignalSource.current] reports it.
 *
 * Every switch between the foreground and the background takes the next [transition] number of its
 * signals, starting from 1; [backgroundTransition] is the number of the latest switch to the
 * background, 0 before any. A switch event carries the same number, so a collector can tell which
 * switches it has already taken into account.
 */
data class AppSide(
    val foreground: Boolean,
    val transition: Long,
    val backgroundTransition: Long,
) {
    companion object {
        /** Before the signals start: nothing was seen yet, so the app counts as in the background. */
        val NotStarted = AppSide(foreground = false, transition = 0, backgroundTransition = 0)
    }
}

/** The app signals together with the side they last reported, from the same source. */
interface AppSignalSource {
    /** The signals in the order they happened. */
    val events: Flow<AppEvent>

    /**
     * The side as of the latest switch. It may be newer than the event a collector is handling,
     * never older: the side is updated before the event of its switch is sent. Any thread.
     */
    fun current(): AppSide
}

/**
 * App signals that also answer which default network they last reported. Events are dropped
 * when a collector falls behind, so a collector that must know the network asks [currentNetwork]
 * on each event instead of keeping the last [AppEvent.NetworkChanged] it saw.
 */
interface NetworkSignalSource : AppSignalSource {
    /**
     * The default network as of the latest network event sent, or null when there is none (no
     * default network, or not started). Any thread.
     */
    fun currentNetwork(): AppEvent.NetworkChanged?
}

/**
 * The event to send when the default network goes from [previous] to [next] (null: no default
 * network), or null when there is nothing to send. Only a different network counts: the same
 * handle with new capabilities or link properties sends nothing.
 */
internal fun networkEvent(
    previous: AppEvent.NetworkChanged?,
    next: AppEvent.NetworkChanged?,
): AppEvent? =
    when {
        next == null -> if (previous == null) null else AppEvent.NetworkLost
        previous?.handle == next.handle -> null
        else -> next
    }

/** Where the default network callback is registered; the device tests wrap the real one. */
internal interface DefaultNetworkSource {
    fun register(callback: ConnectivityManager.NetworkCallback)

    /**
     * Releases [callback]. It throws [IllegalArgumentException] only when the system does not have
     * [callback] registered, as `ConnectivityManager.unregisterNetworkCallback` does; a release that
     * fails for another cause throws another exception. [AppSignals.start] relies on this.
     */
    fun unregister(callback: ConnectivityManager.NetworkCallback)

    /** The default network the system reports now, or null when there is none. */
    fun current(): AppEvent.NetworkChanged?
}

internal class ConnectivityDefaultNetworkSource(
    private val connectivity: ConnectivityManager,
) : DefaultNetworkSource {
    override fun register(callback: ConnectivityManager.NetworkCallback) =
        connectivity.registerDefaultNetworkCallback(callback)

    override fun unregister(callback: ConnectivityManager.NetworkCallback) =
        connectivity.unregisterNetworkCallback(callback)

    override fun current(): AppEvent.NetworkChanged? {
        val network = connectivity.activeNetwork ?: return null
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return null
        return AppEvent.NetworkChanged(network.networkHandle, AppSignals.kindOf(capabilities))
    }
}

/**
 * Turns the app's foreground and background switches and the default network's changes into
 * [events]. It only reports them; it runs no service or background work.
 *
 * Foreground and background follow [lifecycle], which is the whole app's ([ProcessLifecycleOwner])
 * in [forApp], not one activity's: `ON_START` sends [AppEvent.Foreground] and `ON_STOP`
 * [AppEvent.Background]. When [start] is called while the app is already in the foreground, the
 * lifecycle replays `ON_START` and [AppEvent.Foreground] is sent: outside a lifecycle callback it
 * is already sent when [start] returns, inside another observer's `ON_START` callback it comes
 * after that dispatch ends (`AppSignalsTest.theReplayOfAStartOutsideALifecycleCallback` and
 * `theReplayOfAStartInsideALifecycleCallback` record the order).
 *
 * Each of these switches takes the next number, a replayed `ON_START` too, and [current] reports
 * the side with the numbers of the latest switch and of the latest switch to the background
 * ([AppSide]). The numbers only grow and belong to this instance. [stop] keeps them and the side;
 * switches while stopped are not seen. A [start] that finds the lifecycle below started while the
 * side kept is the foreground sends [AppEvent.Background] for it, with the next number.
 *
 * The network comes from `registerDefaultNetworkCallback`. At [start], right after the
 * registration, the default network the system reports now (`activeNetwork`) is taken and sent as
 * [AppEvent.NetworkChanged], before the callback's first report: so [currentNetwork] already has
 * the network the app starts on when [start] returns, and a collector can tell a later switch from
 * it. The callback's first report then names the same network (nothing more is sent) or a later
 * one. Nothing was open before [start], so treating it as a change closes nothing. With no default
 * network at [start] nothing is sent until one appears. [stop] forgets the network, so the next
 * [start] sends the then-current network again.
 *
 * Events are not kept for later collectors: collect [events] before calling [start]. A collector
 * that falls more than [BUFFER] events behind loses the oldest ones.
 *
 * [start] and [stop] run on the main thread (the lifecycle requires it). The network callbacks
 * come on a system thread; the state they share is guarded by one lock.
 */
class AppSignals internal constructor(
    private val lifecycle: Lifecycle,
    private val networks: DefaultNetworkSource,
) : NetworkSignalSource {
    private val lock = Any()
    private val flow =
        MutableSharedFlow<AppEvent>(extraBufferCapacity = BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** The signals in the order they happened. */
    override val events: SharedFlow<AppEvent> = flow.asSharedFlow()

    // Guarded by lock.
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var network: AppEvent.NetworkChanged? = null

    // Guarded by lock: a callback whose release threw, so it may still be registered.
    private var leftover: ConnectivityManager.NetworkCallback? = null

    // Guarded by lock: the network the latest start found.
    private var startedOn: AppEvent.NetworkChanged? = null

    // Written under lock, before the event of its switch is sent; read without it.
    @Volatile
    private var side = AppSide.NotStarted

    private val observer =
        LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    switchTo(foreground = true)
                }

                Lifecycle.Event.ON_STOP -> {
                    switchTo(foreground = false)
                }

                Lifecycle.Event.ON_CREATE,
                Lifecycle.Event.ON_RESUME,
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_DESTROY,
                Lifecycle.Event.ON_ANY,
                -> {}
            }
        }

    /** The side as of the latest switch. It takes no lock, so it can be asked under any other lock. */
    override fun current(): AppSide = side

    /**
     * The network as of the latest network event, read in the lock the network callbacks take, so
     * it is never older than the latest network event sent. [stop] forgets it.
     */
    override fun currentNetwork(): AppEvent.NetworkChanged? = synchronized(lock) { network }

    /**
     * Starts reporting. Calling it again while started does nothing. When the network callback
     * cannot be registered (for example over the system's limit of network requests per app), or
     * the lifecycle refuses the observer, the exception reaches the caller and the signals stay
     * stopped, so a later call can try again. In the second case the registered callback is
     * released first; when that release throws too, its exception is added to the one thrown as
     * suppressed, and the next call releases that callback again before it registers a new one
     * (a callback the system no longer has counts as released). When that release fails again,
     * its exception reaches the caller and the signals stay stopped.
     */
    @MainThread
    fun start() {
        synchronized(lock) {
            if (callback != null) return
            leftover?.let { old ->
                try {
                    networks.unregister(old)
                } catch (_: IllegalArgumentException) {
                    // Not registered: the failed release had released it after all.
                }
                leftover = null
            }
            val cb = DefaultCallback()
            // Set before registering so that a first call that comes on the system thread while
            // register runs is kept: it waits for the lock and then sees cb as the current callback.
            callback = cb
            try {
                networks.register(cb)
            } catch (e: Throwable) {
                callback = null
                throw e
            }
            try {
                lifecycle.addObserver(observer)
            } catch (e: Throwable) {
                // The lifecycle refuses observers off the main thread. The signals stay stopped
                // also when the release fails: a late call of cb finds it is not the callback.
                try {
                    networks.unregister(cb)
                } catch (release: Throwable) {
                    e.addSuppressed(release)
                    leftover = cb
                } finally {
                    callback = null
                    network = null
                }
                throw e
            }
            // The callback's own first report waits for this lock, so the network is still unknown here.
            startedOn = startNetwork()
            startedOn?.let {
                network = it
                flow.tryEmit(it)
            }
            // Stopped while in the foreground and now in the background: the lifecycle replays no
            // ON_STOP, so the switch missed while stopped is sent here.
            if (side.foreground && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                switchTo(foreground = false)
            }
        }
    }

    /**
     * The network the latest [start] found and sent, or null when it found none; a later change
     * does not move it, so the hub can tell a change right after the start from the start.
     */
    internal fun networkAtStart(): AppEvent.NetworkChanged? = synchronized(lock) { startedOn }

    /** The default network the system reports now; null when there is none or it cannot be read. */
    private fun startNetwork(): AppEvent.NetworkChanged? =
        try {
            networks.current()
        } catch (_: Exception) {
            // The callback reports it soon.
            null
        }

    /** Stops reporting and releases the network callback. Calling it while stopped does nothing. */
    @MainThread
    fun stop() {
        synchronized(lock) {
            val cb = callback ?: return
            lifecycle.removeObserver(observer)
            networks.unregister(cb)
            callback = null
            network = null
        }
    }

    /**
     * Numbers a switch, publishes the new side, then sends the switch's event, in that order under
     * the lock, so a collector woken by the event at once already finds the side of it.
     */
    private fun switchTo(foreground: Boolean) {
        synchronized(lock) {
            val number = side.transition + 1
            side = AppSide(foreground, number, if (foreground) side.backgroundTransition else number)
            flow.tryEmit(if (foreground) AppEvent.Foreground(number) else AppEvent.Background(number))
        }
    }

    private inner class DefaultCallback : ConnectivityManager.NetworkCallback() {
        // onAvailable is always followed by onCapabilitiesChanged, which also carries the transport,
        // so a new default network is taken from there.
        override fun onCapabilitiesChanged(
            network: Network,
            capabilities: NetworkCapabilities,
        ) = update { AppEvent.NetworkChanged(network.networkHandle, kindOf(capabilities)) }

        override fun onLost(network: Network) =
            update { current -> current?.takeIf { it.handle != network.networkHandle } }

        private fun update(next: (AppEvent.NetworkChanged?) -> AppEvent.NetworkChanged?) {
            synchronized(lock) {
                // A late call to a callback that stop already released.
                if (callback !== this) return
                val previous = this@AppSignals.network
                val now = next(previous)
                this@AppSignals.network = now
                networkEvent(previous, now)?.let { flow.tryEmit(it) }
            }
        }
    }

    companion object {
        /** How many events wait for a slow collector before the oldest is dropped. */
        const val BUFFER = 64

        /** Signals for the whole app process and its default network. */
        fun forApp(context: Context): AppSignals =
            AppSignals(
                ProcessLifecycleOwner.get().lifecycle,
                ConnectivityDefaultNetworkSource(context.getSystemService(ConnectivityManager::class.java)),
            )

        internal fun kindOf(capabilities: NetworkCapabilities): NetworkKind =
            when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkKind.Wifi
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkKind.Cellular
                else -> NetworkKind.Other
            }
    }
}
