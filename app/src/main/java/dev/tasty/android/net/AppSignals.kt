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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** An app lifecycle or network signal for the connection code. */
sealed interface AppEvent {
    /** The app as a whole came to the foreground. */
    data object Foreground : AppEvent

    /** The app as a whole went to the background. */
    data object Background : AppEvent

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

    fun unregister(callback: ConnectivityManager.NetworkCallback)
}

internal class ConnectivityDefaultNetworkSource(
    private val connectivity: ConnectivityManager,
) : DefaultNetworkSource {
    override fun register(callback: ConnectivityManager.NetworkCallback) =
        connectivity.registerDefaultNetworkCallback(callback)

    override fun unregister(callback: ConnectivityManager.NetworkCallback) =
        connectivity.unregisterNetworkCallback(callback)
}

/**
 * Turns the app's foreground and background switches and the default network's changes into
 * [events]. It only reports them; it runs no service or background work.
 *
 * Foreground and background follow [lifecycle], which is the whole app's ([ProcessLifecycleOwner])
 * in [forApp], not one activity's: `ON_START` sends [AppEvent.Foreground] and `ON_STOP`
 * [AppEvent.Background]. When [start] is called while the app is already in the foreground, the
 * lifecycle replays `ON_START` and [AppEvent.Foreground] is sent at once.
 *
 * The network comes from `registerDefaultNetworkCallback`. Right after registration the system
 * reports the current default network, if there is one. That first report is sent as
 * [AppEvent.NetworkChanged], so a collector learns which network it starts on and can tell a
 * later switch from it; nothing was open before [start], so treating it as a change closes nothing.
 * With no default network at [start] nothing is sent until one appears. [stop] forgets the
 * network, so the next [start] sends the then-current network again.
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
) {
    private val lock = Any()
    private val flow =
        MutableSharedFlow<AppEvent>(extraBufferCapacity = BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** The signals in the order they happened. */
    val events: SharedFlow<AppEvent> = flow.asSharedFlow()

    // Guarded by lock.
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var network: AppEvent.NetworkChanged? = null

    private val observer =
        LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> emit(AppEvent.Foreground)
                Lifecycle.Event.ON_STOP -> emit(AppEvent.Background)
                else -> Unit
            }
        }

    /**
     * Starts reporting. Calling it again while started does nothing. When the network callback
     * cannot be registered (for example over the system's limit of network requests per app), the
     * exception reaches the caller and the signals stay stopped, so a later call can try again.
     */
    @MainThread
    fun start() {
        synchronized(lock) {
            if (callback != null) return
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
                // The lifecycle refuses observers off the main thread.
                networks.unregister(cb)
                callback = null
                throw e
            }
        }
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

    private fun emit(event: AppEvent) {
        synchronized(lock) { flow.tryEmit(event) }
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

        private fun kindOf(capabilities: NetworkCapabilities): NetworkKind =
            when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkKind.Wifi
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkKind.Cellular
                else -> NetworkKind.Other
            }
    }
}
