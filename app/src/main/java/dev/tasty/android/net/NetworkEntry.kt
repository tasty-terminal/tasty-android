package dev.tasty.android.net

import android.content.Context
import androidx.annotation.WorkerThread
import dev.tasty.android.AppNet
import dev.tasty.android.core.filePeerKeyStore
import kotlinx.coroutines.Dispatchers
import uniffi.tasty_net.LocalNetworkCheck
import uniffi.tasty_net.PeerKeyStore
import uniffi.tasty_net.SetupFailure
import uniffi.tasty_net.SshPrompt
import uniffi.tasty_net.SshSettingInput
import uniffi.tasty_net.SshSettingValue
import uniffi.tasty_net.SshSetup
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
 * The library wants one [TastyNet] per app process, so the app takes its entry from [forApp], which
 * always gives it the process's question broker and local network gate ([AppNet]). Tests open
 * entries over their own folders with [open].
 *
 * The entry is made with the embedded SSH backend set up over two folders next to the key folder:
 * the SSH home [sshHome] and the SSH folder [sshFolder] ([sshSetup]). Making the entry passes their
 * paths only: the library opens no SSH file and no connection until an SSH call, and the folders
 * are made and checked before the first one (see [SshReady]). So the device key does not depend on
 * the state of the SSH files.
 */
class NetworkEntry private constructor(
    val net: TastyNet,
    val peerStore: PeerKeyStore,
    /** The SSH home folder the library expands `~/` and `%d` against. */
    val sshHome: File,
    /** The SSH folder the library reads as `~/.ssh`. */
    val sshFolder: SshFolder,
    /** The broker that answers the questions of SSH connections; it lives as long as the entry. */
    val prompts: SshPromptBroker,
    /** The local network check the library was given, or null; for the tests of [forApp]. */
    internal val localNetworkCheck: LocalNetworkCheck?,
) : AutoCloseable {
    /** Frees the library object. The app's entry from [forApp] lives as long as the process. */
    override fun close() = net.close()

    companion object {
        private val app = ProcessOnce<NetworkEntry>(Dispatchers.IO)

        private val random = SecureRandom()

        /**
         * Opens an entry over [keyDir], with the SSH home [SSH_HOME_DIR_NAME] and the SSH folder
         * [SshFolder.DIR_NAME] in the same parent folder, [prompts] answering the questions of SSH
         * connections and [localNetworkCheck] the library's local network check (with none, the
         * library connects without asking; the defaults are for tests' own entries). The library
         * asks [prompt], which is [prompts] unless a test puts a recorder in front of it. The
         * broker's wait for an answer is taken from the library's settings. It blocks on file I/O, so it
         * must not run on the UI thread.
         *
         * @throws SetupFailure when the device key cannot be made or read, and
         *   [SetupFailure.InvalidSshHome] or [SetupFailure.InvalidSshSetting] when the library
         *   refuses the SSH setup (checked before the device key is made).
         */
        @WorkerThread
        fun open(
            keyDir: File,
            prompts: SshPromptBroker = SshPromptBroker(),
            localNetworkCheck: LocalNetworkCheck? = null,
            prompt: SshPrompt = prompts,
        ): NetworkEntry {
            val parent = keyDir.absoluteFile.parentFile ?: keyDir.absoluteFile
            val sshHome = File(parent, SSH_HOME_DIR_NAME)
            val sshFolder = SshFolder(File(parent, SshFolder.DIR_NAME))
            val store = filePeerKeyStore(File(keyDir, PEERS_DIR_NAME).absolutePath)
            val net =
                TastyNet.newWithSsh(
                    config(keyDir),
                    sshSetup(sshHome, sshFolder),
                    store,
                    prompt,
                    localNetworkCheck,
                )
            prompts.useSettings(net.settings())
            return NetworkEntry(net, store, sshHome, sshFolder, prompts, localNetworkCheck)
        }

        /**
         * The entry of this app process over the key folder of [DeviceIdentity.KEY_DIR_NAME] under the
         * no-backup files folder, with the process's question broker and local network gate
         * ([AppNet.prompts], [AppNet.gate]; the gate's wait is taken from the library's settings).
         * The first call opens it on [Dispatchers.IO] and starts its event pump ([AppNet.events]);
         * later calls return the same entry. The entry and its pump are kept together also when that
         * first caller is cancelled meanwhile ([ProcessOnce]). A failed open is not kept, so the next
         * call tries again.
         *
         * @throws SetupFailure when the device key cannot be made or read, or the library refuses
         *   the SSH setup.
         */
        suspend fun forApp(context: Context): NetworkEntry =
            app.get {
                val parts = AppNet.of(context)
                open(File(context.noBackupFilesDir, DeviceIdentity.KEY_DIR_NAME), parts.prompts, parts.gate)
                    .also { entry ->
                        val settings = entry.net.settings()
                        parts.gate.useSettings(settings)
                        parts.useSettings(settings)
                        parts.entryOpened(entry)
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
         * - There is no P2P path, so `openAttach` and `openRequest` (P2P only) fail with `NoPath`.
         *   The app is to connect over SSH (`openSshAttach`, `openSshRequest`, set up by
         *   [sshSetup]); it opens SSH sessions for its own reads through [SshConnections], and no
         *   app code opens such a connection yet.
         *   Without P2P no `p2p.lock` is made in the key folder. Only the debug-only pairing lab adds
         *   a P2P path to this configuration (`net/pairing/PairedLink.kt`).
         */
        fun config(keyDir: File): TastyNetConfig =
            TastyNetConfig(
                keyDir = keyDir.absolutePath,
                instanceId = newInstanceId(),
                caps = emptyList(),
                p2p = null,
                settings = emptyList(),
            )

        /**
         * The SSH setup of an entry with the SSH home [home] and the SSH folder [folder].
         *
         * - The SSH folder is the app's `ssh` folder under the no-backup files folder, read as
         *   `~/.ssh`. The SSH home is a folder of its own under the same folder, in which the app
         *   puts no file, so `~/` and `%d` in the configuration do not lead to the app's key
         *   folders. It moves only the base of those paths: absolute paths in the configuration are
         *   read as given.
         * - The library adds no system configuration and no global known hosts file, so host keys
         *   come only from the user's known hosts list: `known_hosts` and `known_hosts2` in the SSH
         *   folder, or instead the files the configuration names in `UserKnownHostsFile`. The app sets
         *   no host key policy of its own: `StrictHostKeyChecking` of the configuration holds, except
         *   that the library skips `no` and `off`.
         * - One setting: a command may leave [EXEC_OUTPUT_BUFFER] bytes unread. The library's other
         *   values hold (for one, `embedded.prompt_timeout` and `embedded.auth_timeout`). The local
         *   user name is the library's default, from `USER`.
         */
        fun sshSetup(
            home: File,
            folder: SshFolder,
        ): SshSetup =
            SshSetup(
                home = home.absolutePath,
                sshDir = folder.dir.absolutePath,
                settings =
                    listOf(
                        SshSettingInput(
                            EXEC_OUTPUT_BUFFER_KEY,
                            SshSettingValue.Bytes(EXEC_OUTPUT_BUFFER.toULong()),
                        ),
                    ),
            )

        /** 16 random bytes as 32 lowercase hex digits. */
        internal fun newInstanceId(): String {
            val bytes = ByteArray(INSTANCE_ID_BYTES)
            random.nextBytes(bytes)
            return bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        }

        /**
         * The SSH home folder under the no-backup files folder, next to the key folder. It holds no
         * file of the app.
         */
        const val SSH_HOME_DIR_NAME = "ssh-home"

        /** The folder under the key folder that holds one record per peer. */
        const val PEERS_DIR_NAME = "peers"

        /** The library's setting of how much output of a command may wait unread, for each stream. */
        const val EXEC_OUTPUT_BUFFER_KEY = "exec.output_buffer"

        /**
         * How much of each stream of a command may wait unread, in bytes. The library takes output
         * as fast as it comes and ends the command with the first byte past this, so it is above
         * the most the app reads of any command: output the app would show whole never ends so,
         * however late it is read.
         */
        const val EXEC_OUTPUT_BUFFER = 16 * 1024 * 1024

        private const val INSTANCE_ID_BYTES = 16
    }
}
