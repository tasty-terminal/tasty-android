package dev.tasty.android

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.core.content.ContextCompat
import dev.tasty.android.hub.HubProcess
import dev.tasty.android.net.AndroidLocalNetworkPermission
import dev.tasty.android.net.AppSignalHub
import dev.tasty.android.net.AppSignals
import dev.tasty.android.net.HostEndpoints
import dev.tasty.android.net.KeyVault
import dev.tasty.android.net.LocalNetworkGate
import dev.tasty.android.net.NetEvents
import dev.tasty.android.net.NetworkEntry
import dev.tasty.android.net.NetworkSignalSource
import dev.tasty.android.net.PassphraseRelay
import dev.tasty.android.net.PeerKeys
import dev.tasty.android.net.SshConnections
import dev.tasty.android.net.SshFolder
import dev.tasty.android.net.SshKeys
import dev.tasty.android.net.SshOpenBackendNet
import dev.tasty.android.net.SshProfiles
import dev.tasty.android.net.SshPromptBroker
import dev.tasty.android.net.remote.PeerKeyChange
import dev.tasty.android.net.remote.RemoteTastyLinks
import dev.tasty.android.net.remote.requestOpener
import dev.tasty.android.settings.transfer.SettingsTransfer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import uniffi.tasty_net.SettingEntry
import java.time.Duration

/**
 * The app process: it ends an import that the last process left unfinished, makes the process's
 * network objects ([AppNet]) and starts the app signals.
 */
class TastyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        HubProcess.watch(this)
        // Before any activity reads the language or the settings.
        SettingsTransfer.finishPending(this)
        val net = AppNet.of(this)
        if (!net.hub.start()) {
            // Only the cause's name: the activity's next start tries again.
            Log.w(TAG, "app signals did not start: ${net.hub.startFailure.orEmpty()}")
        }
    }

    private companion object {
        const val TAG = "TastyApp"
    }
}

/**
 * The network objects of the app process, one each: the app signals, the question broker, the
 * local network gate, the SSH connections and the hub that applies the signals to them. The app's
 * [NetworkEntry] ([NetworkEntry.forApp]) is made with this broker and gate, whoever asks for it
 * first; once it is open, [events] reads its event stream.
 *
 * Making them opens no connection and no file (it may read where the app's folders are); [TastyApp]
 * makes them at the start of the process.
 */
class AppNet private constructor(
    context: Context,
) {
    private val appSignals = AppSignals.forApp(context)

    /**
     * The app signals of this process, to read only: the side, the default network and their
     * events. The hub starts them; a reader cannot start or stop them.
     */
    val signals: NetworkSignalSource = object : NetworkSignalSource by appSignals {}

    /** Answers the questions of SSH connections. */
    val prompts = SshPromptBroker()

    /** Answers the library's local network check. */
    val gate = LocalNetworkGate(AndroidLocalNetworkPermission(context), ContextCompat.getMainExecutor(context))

    /**
     * The app's SSH profiles. The connections read them, and a screen hands this same store to
     * [SshConnections.renameProfile], [SshConnections.updateProfile],
     * [SshConnections.removeProfile] and [SshConnections.deleteKey].
     */
    val profiles = SshProfiles.forApp(context)

    /** The app's SSH folder (config, known hosts, public keys). */
    val sshFolder = SshFolder.forApp(context)

    /** Where the profiles connect, as screens read it; the Remote page matches sessions with it. */
    val endpoints = HostEndpoints()

    /** The app's SSH keys, the key files of [SshConnections.deleteKey]. */
    val keys = SshKeys(KeyVault.forApp(context), sshFolder, profiles)

    /** Passes the passphrases of app keys on to the screen in front. */
    val passphrases = PassphraseRelay()

    /** The one way the app opens SSH. */
    val connections =
        SshConnections(SshOpenBackendNet(context, profiles), prompts, gate).also {
            it.passphraseScreen = passphrases
        }

    /** Applies the app signals; started by [TastyApp], started again by each activity start after a failure. */
    val hub = AppSignalHub(appSignals, prompts, gate, connections)

    /**
     * The links to the remote Tastys of the profiles, over [connections]. A key change the user
     * accepts is recorded through the app's entry ([PeerKeys]). The host workspace picker owns the link while visible.
     */
    val remoteTasty =
        RemoteTastyLinks(
            connections.requestOpener(),
            PeerKeyChange { peer, deviceId -> runBlocking { PeerKeys.forApp(context) }.reregister(peer, deviceId) },
            signals,
            CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

    /**
     * The library's `sftp.request_timeout`: how long an SFTP request waits, for the words of one
     * that timed out. Its default until the app's entry is open and its settings are read.
     */
    @Volatile var sftpRequestTimeout: Duration = SFTP_REQUEST_TIMEOUT
        private set

    /** Takes [sftpRequestTimeout] from the library's settings; keeps it when unreadable. */
    internal fun useSettings(settings: List<SettingEntry>) {
        settings
            .firstOrNull { it.key == SFTP_REQUEST_TIMEOUT_KEY }
            ?.let { SshPromptBroker.parseDuration(it.value) }
            ?.let { sftpRequestTimeout = it }
    }

    /** The event pump of the app's entry; null until the entry is open. */
    @Volatile var events: NetEvents? = null
        private set

    /** Starts the event pump of [entry], the app's entry, once. */
    internal fun entryOpened(entry: NetworkEntry) {
        synchronized(this) {
            if (events != null) return
            events = NetEvents(entry.net).also { it.start() }
        }
    }

    companion object {
        /** The library's default of `sftp.request_timeout`. */
        val SFTP_REQUEST_TIMEOUT: Duration = Duration.ofSeconds(10)

        /** The library's setting of the SFTP request wait. */
        const val SFTP_REQUEST_TIMEOUT_KEY = "sftp.request_timeout"

        @Volatile private var app: AppNet? = null

        /** The objects of this process; the first call makes them. */
        fun of(context: Context): AppNet =
            app ?: synchronized(this) {
                app ?: AppNet(context.applicationContext).also { app = it }
            }
    }
}
