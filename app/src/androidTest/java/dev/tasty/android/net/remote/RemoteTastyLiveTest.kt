package dev.tasty.android.net.remote

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.core.RemoteWorkspaceOverview
import dev.tasty.android.core.SshProfile
import dev.tasty.android.core.TastyDiscovery
import dev.tasty.android.net.AndroidLocalNetworkPermission
import dev.tasty.android.net.AppEvent
import dev.tasty.android.net.AppSide
import dev.tasty.android.net.AppSignalSource
import dev.tasty.android.net.ExecRead
import dev.tasty.android.net.KeyVault
import dev.tasty.android.net.LocalNetworkGate
import dev.tasty.android.net.NetworkEntry
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.SshConnections
import dev.tasty.android.net.SshKeys
import dev.tasty.android.net.SshOpenBackendNet
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.SshProfiles
import dev.tasty.android.net.SshPromptBroker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.ExecEventRecord
import java.io.File
import java.security.KeyStore
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reads the workspaces of a real desktop Tasty over SSH, when the run names it with the
 * instrumentation arguments `liveSshHost`, `liveSshPort`, `liveSshUser`, `liveKnownHostsHex` (the
 * known hosts line of the server, as hex) and `liveKeyHex` (the OpenSSH private key text the
 * server accepts, as hex). The key is given by the run and is never part of the repository; the
 * test keys of [dev.tasty.android.net.SshKeyFixtures] are for stand-in peers only.
 *
 * Optional arguments: `liveTastyProgram`, the remote `tasty` program when it is not on the remote
 * `PATH`; `liveDataDir`, the data folder under the remote home when it is not `.tasty` (a debug
 * build uses `.tasty-debug`); `liveWorkspaces` and `liveSurfaces`, the counts the desktop lists at
 * the same time (`tasty list workspaces`, `tasty list surfaces`), which the overview is to match.
 *
 * The remote Tasty is to take request channels and answer `workspace.overview` on them. Without
 * the arguments every test is skipped. Each test has its own objects over a folder of its own and
 * a Keystore key of its own, and ends them. The logs carry states and counts only, never a token,
 * a name or a title the remote sent.
 */
@RunWith(AndroidJUnit4::class)
class RemoteTastyLiveTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val host = args.getString("liveSshHost")
    private val port = args.getString("liveSshPort")
    private val user = args.getString("liveSshUser")
    private val knownHosts = args.getString("liveKnownHostsHex")?.let(::fromHex)
    private val key = args.getString("liveKeyHex")
    private val program = args.getString("liveTastyProgram")
    private val dataDir = args.getString("liveDataDir")
    private val workspaces = args.getString("liveWorkspaces")?.toInt()
    private val surfaces = args.getString("liveSurfaces")?.toInt()
    private val permission = AndroidLocalNetworkPermission(context)

    private fun needsATasty() {
        assumeTrue("no remote Tasty given", listOf(host, port, user, knownHosts, key).all { it != null })
        if (permission.required() && !permission.granted()) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, AndroidLocalNetworkPermission.NAME)
        }
    }

    /** App signals that stay in the foreground and send nothing. */
    private object InFront : AppSignalSource {
        override val events: Flow<Nothing> = MutableSharedFlow()

        override fun current() = AppSide(foreground = true, transition = 1, backgroundTransition = 0)
    }

    /**
     * One test's objects: the entry, the SSH folder, the key vault, a profile of the remote Tasty
     * with the given key, the connections over the real backend, and a link to the remote Tasty.
     */
    private inner class Rig : AutoCloseable {
        val dir = File(context.cacheDir, "remote-tasty-live-${System.nanoTime()}")
        private val vaultAlias = "tasty-key-vault-live-${System.nanoTime()}"
        val prompts = SshPromptBroker()
        val gate = LocalNetworkGate(permission, ContextCompat.getMainExecutor(context))
        val entry = NetworkEntry.open(File(dir, "keys"), prompts, gate)
        private val vault = KeyVault(File(dir, "vault"), vaultAlias)
        val profiles = SshProfiles(File(dir, "profiles"))
        val profile: SshProfile
        private val backend: SshOpenBackendNet
        val connections: SshConnections
        val opens = AtomicInteger()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val counting: RequestOpener
        var link: RemoteTasty
            private set

        init {
            entry.sshFolder.prepare()
            entry.sshFolder.writeConfig("Host $ALIAS\n  HostName $host\n  Port $port\n  User $user\n".toByteArray())
            entry.sshFolder.knownHostsFile.writeText(knownHosts + "\n")
            val secret = fromHexBytes(key!!)
            try {
                SshKeys(vault, entry.sshFolder, profiles).importKey(KEY, secret)
            } finally {
                secret.fill(0)
            }
            val discovery = TastyDiscovery(program, null, dataDir, null, null)
            profile = profiles.add(ALIAS, listOf(KEY), discovery)
            backend = SshOpenBackendNet({ entry }, vault, profiles)
            connections = SshConnections(backend, prompts, gate)
            gate.follow(AppEvent.Foreground(1))
            prompts.follow(AppEvent.Foreground(1))
            connections.admit()
            val real = connections.requestOpener()
            counting =
                object : RequestOpener {
                    override fun open(
                        owner: SshOwner,
                        profileId: String,
                    ): PendingOpen = real.open(owner, profileId).also { opens.incrementAndGet() }

                    override fun release(owner: SshOwner) = real.release(owner)
                }
            link = makeLink()
        }

        private fun makeLink(): RemoteTasty =
            RemoteTasty(
                profile.id,
                counting,
                { peer, id -> entry.net.reregisterPeer(peer, id) },
                InFront,
                scope,
            )

        /** Ends the link and makes a new one for the same profile, as a later visit would. */
        fun relink() {
            link.close()
            link = makeLink()
        }

        /** The trust record file of the profile. */
        val record: File get() = File(dir, "keys/${NetworkEntry.PEERS_DIR_NAME}/${profile.id}.id")

        /** Waits until the link's state passes [done], and returns it. */
        fun awaitState(done: (RemoteTastyState) -> Boolean): RemoteTastyState {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            while (true) {
                val now = link.state.value
                if (done(now)) return now
                check(System.nanoTime() < end) { "the link stayed ${kind(now)}" }
                Thread.sleep(50)
            }
        }

        /** Connects or refreshes with [start] and waits for the read that follows. */
        fun read(start: () -> Unit): RemoteTastyState {
            start()
            return awaitState {
                it is RemoteTastyState.OpenFailed ||
                    it is RemoteTastyState.OpenStopped ||
                    (it is RemoteTastyState.Connected && it.overview != OverviewState.Loading)
            }
        }

        /** The standard output of [command] on the profile's host. */
        fun run(command: String): String {
            val owner = SshOwner { }
            val opened = connections.openExec(owner, profile.id, command, Duration.ofSeconds(30)).await()
            val exec = (opened as OpenResult.Opened).value
            val out = StringBuilder()
            try {
                while (true) {
                    when (val read = exec.next(Duration.ofSeconds(30))) {
                        is ExecRead.Event -> {
                            when (val event = read.event) {
                                is ExecEventRecord.Stdout -> out.append(String(event.bytes, Charsets.UTF_8))
                                is ExecEventRecord.Exit -> return out.toString()
                                else -> Unit
                            }
                        }

                        else -> {
                            error("the command ended with ${read.javaClass.simpleName}")
                        }
                    }
                }
            } finally {
                exec.close()
                connections.release(owner)
            }
        }

        override fun close() {
            link.close()
            connections.openHandles.forEach { it.close() }
            backend.close()
            entry.close()
            scope.cancel()
            dir.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(vaultAlias)
        }
    }

    private fun kind(state: RemoteTastyState): String =
        when (state) {
            is RemoteTastyState.Connected -> "Connected(${state.overview.javaClass.simpleName})"
            is RemoteTastyState.OpenFailed -> "OpenFailed(${state.problem.javaClass.simpleName})"
            else -> state.toString()
        }

    private fun say(text: String) = Log.i(TAG, text)

    /** The overview of a listed state, or a failure that names the state's kind. */
    private fun listed(state: RemoteTastyState): RemoteWorkspaceOverview {
        val overview = (state as? RemoteTastyState.Connected)?.overview
        assertTrue(kind(state), overview is OverviewState.Listed)
        return (overview as OverviewState.Listed).overview
    }

    /** Logs the counts of [overview] and checks them against the desktop's when the run gave them. */
    private fun checkCounts(
        label: String,
        overview: RemoteWorkspaceOverview,
    ) {
        val listedWorkspaces = overview.workspaces.size
        val listedSurfaces = overview.workspaces.sumOf { it.surfaces.size }
        say(
            "$label: workspaces $listedWorkspaces, surfaces $listedSurfaces, capabilities ${overview.capabilities.size}",
        )
        workspaces?.let { assertEquals("workspaces", it, listedWorkspaces) }
        surfaces?.let { assertEquals("surfaces", it, listedSurfaces) }
    }

    /** The app's log since the device started, as text. */
    private fun appLog(): String {
        val pfd = instrumentation.uiAutomation.executeShellCommand("logcat -d")
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { String(it.readBytes(), Charsets.UTF_8) }
    }

    @Test
    fun theOverviewListsTheDesktopsWorkspacesAndTheFirstOpenRecordsThePeerOnce() {
        needsATasty()
        Rig().use { rig ->
            val first = rig.read { rig.link.connect() }
            say("first: ${kind(first)}")
            checkCounts("first", listed(first))
            assertTrue(rig.record.exists())
            assertEquals(1, checkNotNull(rig.record.parentFile?.listFiles()).size)
            val recorded = rig.record.readText()
            val written = rig.record.lastModified()
            val id = rig.entry.peerStore.get(rig.profile.id)
            assertNotNull(id)

            // A second open, from a new link, trusts the record and does not write it.
            rig.relink()
            val second = rig.read { rig.link.connect() }
            say("second: ${kind(second)}")
            checkCounts("second", listed(second))
            assertEquals(recorded, rig.record.readText())
            assertEquals(written, rig.record.lastModified())
            assertEquals(id, rig.entry.peerStore.get(rig.profile.id))
            assertEquals(2, rig.opens.get())
        }
    }

    @Test
    fun theRecordTokenIsNowhereInTheLogOrTheStates() {
        needsATasty()
        Rig().use { rig ->
            val state = rig.read { rig.link.connect() }
            say("token check: ${kind(state)}")
            listed(state)
            // The record file itself, read without the remote program: the token is counted, never shown.
            val text = rig.run("cat ~/${dataDir ?: DEFAULT_DATA_DIR}/$RECORD_FILE")
            val token = checkNotNull(TOKEN.find(text)) { "no token in the record" }.groupValues[1]
            val inRecord = text.windowed(token.length).count { it == token }
            val inLog = appLog().split(token).size - 1
            val inStates = state.toString().split(token).size - 1
            say("token: in the record $inRecord, in the log $inLog, in the states $inStates")
            assertTrue(inRecord >= 1)
            assertEquals(0, inLog)
            assertEquals(0, inStates)
        }
    }

    private companion object {
        const val TAG = "RemoteTastyLiveTest"
        const val ALIAS = "live"
        const val KEY = "live-key"
        const val DEFAULT_DATA_DIR = ".tasty"
        const val RECORD_FILE = "tasty.port.record-v2"

        val TOKEN = Regex("\"token\"\\s*:\\s*\"([0-9a-f]{64})\"")

        fun fromHexBytes(hex: String): ByteArray = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        fun fromHex(hex: String): String = String(fromHexBytes(hex), Charsets.UTF_8)
    }
}
