package dev.tasty.android.net

import android.content.Context
import androidx.annotation.WorkerThread
import dev.tasty.android.core.filePeerKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.tasty_net.PeerKeyStore
import uniffi.tasty_net.SetupFailure
import uniffi.tasty_net.TastyNet
import uniffi.tasty_net.TastyNetConfig
import java.io.File
import java.security.SecureRandom

/**
 * The entry object of the Tasty network library ([TastyNet]) over one key folder, with the app's
 * file peer key store in the folder's [PEERS_DIR_NAME] folder as its trust store. Making it makes
 * or reads the device key in the key folder. The handshakes of [net] check and record peers in
 * [peerStore]; the app reads records for display through the same object.
 *
 * The library wants one [TastyNet] per app process, so the app takes its entry from [forApp].
 * Tests open entries over their own folders with [open].
 */
class NetworkEntry private constructor(
    val net: TastyNet,
    val peerStore: PeerKeyStore,
) : AutoCloseable {
    /** Frees the library object. The app's entry from [forApp] lives as long as the process. */
    override fun close() = net.close()

    companion object {
        private val appLock = Mutex()

        @Volatile private var app: NetworkEntry? = null

        private val random = SecureRandom()

        /**
         * Opens an entry over [keyDir]. It blocks on file I/O, so it must not run on the UI thread.
         *
         * @throws SetupFailure when the device key cannot be made or read.
         */
        @WorkerThread
        fun open(keyDir: File): NetworkEntry {
            val store = filePeerKeyStore(File(keyDir, PEERS_DIR_NAME).absolutePath)
            return NetworkEntry(TastyNet(config(keyDir), store), store)
        }

        /**
         * The entry of this app process over the key folder of [DeviceIdentity.KEY_DIR_NAME] under the
         * no-backup files folder. The first call opens it on [Dispatchers.IO]; later calls return the
         * same entry. A failed open is not kept, so the next call tries again.
         *
         * @throws SetupFailure when the device key cannot be made or read.
         */
        suspend fun forApp(context: Context): NetworkEntry {
            app?.let { return it }
            return appLock.withLock {
                app ?: withContext(Dispatchers.IO) {
                    open(File(context.noBackupFilesDir, DeviceIdentity.KEY_DIR_NAME))
                }.also { app = it }
            }
        }

        /**
         * The setup of an entry over [keyDir].
         *
         * - The instance ID is a new random value (16 bytes as hex) for every entry, so every process
         *   has its own. In the v0.1.0 library a handshake sends it (on the token path also signs it with
         *   the rest of the handshake) and tells a connection to this same instance from one to another
         *   by it, and the connection list keeps the peer's value (in its display form) in memory for the
         *   connection and for up to `connections.keep_closed` ended entries. It is not stored: no rule in
         *   the v0.1.0 documents has a peer keep it across restarts or installs.
         * - The capability list is empty: the app serves no request channel, so it has no handler for
         *   `net.request` to offer.
         * - There is no P2P path. In this version of the bindings P2P is the only path that opens
         *   connections, so every open fails with `NoPath`; the SSH path the app is planned to use comes
         *   with a later version of the bindings. Without P2P no `p2p.lock` is made in the key folder.
         */
        fun config(keyDir: File): TastyNetConfig =
            TastyNetConfig(
                keyDir = keyDir.absolutePath,
                instanceId = newInstanceId(),
                caps = emptyList(),
                p2p = null,
                settings = emptyList(),
            )

        /** 16 random bytes as 32 lowercase hex digits. */
        internal fun newInstanceId(): String {
            val bytes = ByteArray(INSTANCE_ID_BYTES)
            random.nextBytes(bytes)
            return bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        }

        /** The folder under the key folder that holds one record per peer. */
        const val PEERS_DIR_NAME = "peers"

        private const val INSTANCE_ID_BYTES = 16
    }
}
