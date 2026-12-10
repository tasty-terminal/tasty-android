package dev.tasty.android.net.remote

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.core.SshProfile
import dev.tasty.android.core.TastyDiscovery
import dev.tasty.android.net.AndroidLocalNetworkPermission
import dev.tasty.android.net.AppEvent
import dev.tasty.android.net.AppSide
import dev.tasty.android.net.AppSignalSource
import dev.tasty.android.net.CancelToken
import dev.tasty.android.net.ExecRead
import dev.tasty.android.net.KeyVault
import dev.tasty.android.net.LocalNetworkGate
import dev.tasty.android.net.NetworkEntry
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.ReopenReason
import dev.tasty.android.net.RequestPort
import dev.tasty.android.net.SshCause
import dev.tasty.android.net.SshConnections
import dev.tasty.android.net.SshKeyFixtures
import dev.tasty.android.net.SshKeys
import dev.tasty.android.net.SshNotice
import dev.tasty.android.net.SshOpenBackend
import dev.tasty.android.net.SshOpenBackendNet
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.SshProfiles
import dev.tasty.android.net.SshPromptBroker
import dev.tasty.android.net.SshQuestionHandle
import dev.tasty.android.net.SshQuestionScreen
import dev.tasty.android.net.StopReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.ExecEventRecord
import uniffi.tasty_net.TooOld
import java.io.File
import java.security.KeyStore
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Opens request channels over the real library to stand-in peers of a remote Tasty, when the run
 * names them with the instrumentation arguments `peerSshHost`, `peerSshPort`, `peerSshUser`,
 * `peerKnownHostsHex` (the known hosts line of the server, as hex), `peerAltPort` and
 * `peerAltKnownHostsHex` (a second server of the same account and files), and `peerFakeDir`, a
 * remote folder of programs that answer the port discovery as `tasty` would:
 *
 * - `record/tasty`: `port --record` prints the record file `record/rec` of a running
 *   `demo-server` of tasty-network, which takes request channels but does not offer the
 *   `net.request` capability in its handshake.
 * - `portonly/tasty`: refuses `--record` with exit code 2, as a Tasty from before the record
 *   does, and prints a bare port for `port`.
 * - `v1ack/tasty`: `port --record` prints `v1ack/rec`, a record whose port answers every first
 *   line with the refusing ACK of handshake v1.
 *
 * The servers are to accept [SshKeyFixtures.OPENSSH_PLAIN]. Without the arguments every test is
 * skipped. Each test has its own objects over a folder of its own and a Keystore key of its own,
 * and ends them. The logs carry states and counts only, never a token or text the server sent.
 */
@RunWith(AndroidJUnit4::class)
class RemoteTastyPeerTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val host = args.getString("peerSshHost")
    private val port = args.getString("peerSshPort")
    private val user = args.getString("peerSshUser")
    private val knownHosts = args.getString("peerKnownHostsHex")?.let(::fromHex)
    private val altPort = args.getString("peerAltPort")
    private val altKnownHosts = args.getString("peerAltKnownHostsHex")?.let(::fromHex)
    private val fakeDir = args.getString("peerFakeDir")
    private val permission = AndroidLocalNetworkPermission(context)

    private fun needsPeers() {
        assumeTrue(
            "no stand-in peers given",
            listOf(host, port, user, knownHosts, altPort, altKnownHosts, fakeDir).all { it != null },
        )
        if (permission.required() && !permission.granted()) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, AndroidLocalNetworkPermission.NAME)
        }
    }

    /** App signals that stay in the foreground and send nothing. */
    private object InFront : AppSignalSource {
        override val events: Flow<Nothing> = MutableSharedFlow()

        override fun current() = AppSide(foreground = true, transition = 1, backgroundTransition = 0)
    }

    /** Questions the library asks, as they are shown and taken away. */
    private class Questions : SshQuestionScreen {
        val shown = CountDownLatch(1)
        val hidden = AtomicInteger()

        override fun show(question: SshQuestionHandle) = shown.countDown()

        override fun hide(question: SshQuestionHandle) {
            hidden.incrementAndGet()
        }
    }

    /**
     * One test's objects: the entry, the SSH folder, the key vault, a profile whose discovery runs
     * [program] in the fake folder, the connections over [wrap] of the real backend, and a link to
     * the profile's remote Tasty.
     */
    private inner class Rig(
        program: String,
        knownHost: Boolean = true,
        wrap: (SshOpenBackend, () -> SshConnections) -> SshOpenBackend = { real, _ -> real },
    ) : AutoCloseable {
        val dir = File(context.cacheDir, "remote-tasty-peer-${System.nanoTime()}")
        private val vaultAlias = "tasty-key-vault-peer-${System.nanoTime()}"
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
        val link: RemoteTasty

        init {
            entry.sshFolder.prepare()
            writeConfig(port!!)
            entry.sshFolder.knownHostsFile.writeText(if (knownHost) knownHosts + "\n" + altKnownHosts + "\n" else "")
            SshKeys(vault, entry.sshFolder, profiles).importKey(KEY, SshKeyFixtures.OPENSSH_PLAIN.toByteArray())
            val discovery = TastyDiscovery("$fakeDir/$program", null, NO_DATA_DIR, null, null)
            profile = profiles.add(ALIAS, listOf(KEY), discovery)
            backend = SshOpenBackendNet({ entry }, vault, profiles)
            lateinit var made: SshConnections
            made = SshConnections(wrap(backend) { made }, prompts, gate)
            connections = made
            gate.follow(AppEvent.Foreground(1))
            prompts.follow(AppEvent.Foreground(1))
            connections.admit()
            val real = connections.requestOpener()
            val counting =
                object : RequestOpener {
                    override fun open(
                        owner: SshOwner,
                        profileId: String,
                    ): PendingOpen = real.open(owner, profileId).also { opens.incrementAndGet() }

                    override fun release(owner: SshOwner) = real.release(owner)
                }
            link =
                RemoteTasty(
                    profile.id,
                    counting,
                    { peer, id -> entry.net.reregisterPeer(peer, id) },
                    InFront,
                    scope,
                )
        }

        fun writeConfig(port: String) {
            entry.sshFolder.writeConfig("Host $ALIAS\n  HostName $host\n  Port $port\n  User $user\n".toByteArray())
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

    /** The app's log since the device started, as text. */
    private fun appLog(): String {
        val pfd = instrumentation.uiAutomation.executeShellCommand("logcat -d")
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { String(it.readBytes(), Charsets.UTF_8) }
    }

    /**
     * The token of the record at [path] on the remote host; then that the app's log and [states]
     * hold it nowhere, while the record file itself holds it.
     */
    private fun checkTokenNotShown(
        rig: Rig,
        path: String,
        states: List<RemoteTastyState>,
    ) {
        val text = rig.run("cat $path")
        val token = checkNotNull(TOKEN.find(text)) { "no token in the record" }.groupValues[1]
        val inRecord = text.windowed(token.length).count { it == token }
        val inLog = appLog().split(token).size - 1
        val inStates = states.sumOf { it.toString().split(token).size - 1 }
        say("token: in the record $inRecord, in the log $inLog, in the states $inStates")
        assertTrue(inRecord >= 1)
        assertEquals(0, inLog)
        assertEquals(0, inStates)
    }

    @Test
    fun aRecordIsFoundAndTheFirstOpenRecordsThePeerOnce() {
        needsPeers()
        Rig("record/tasty").use { rig ->
            rig.link.connect()
            val first = rig.awaitState { it is RemoteTastyState.Connected && it.overview != OverviewState.Loading }
            say("first: ${kind(first)}")
            // The stand-in does not offer net.request: the channel opens and no overview is asked.
            assertTrue(kind(first), (first as RemoteTastyState.Connected).overview == OverviewState.RequestsNotOffered)
            assertTrue(rig.record.exists())
            val peers = checkNotNull(rig.record.parentFile?.listFiles())
            assertEquals(1, peers.size)
            val recorded = rig.record.readText()
            val written = rig.record.lastModified()
            val id = rig.entry.peerStore.get(rig.profile.id)
            assertNotNull(id)

            // A second open trusts the record and does not write it.
            rig.link.connect()
            val second = rig.awaitState { it is RemoteTastyState.Connected && it.overview != OverviewState.Loading }
            assertTrue(
                kind(second),
                (second as RemoteTastyState.Connected).overview == OverviewState.RequestsNotOffered,
            )
            assertEquals(recorded, rig.record.readText())
            assertEquals(written, rig.record.lastModified())
            assertEquals(id, rig.entry.peerStore.get(rig.profile.id))
            assertEquals(2, rig.opens.get())
            checkTokenNotShown(rig, "$fakeDir/record/rec", listOf(first, second))
        }
    }

    @Test
    fun aTastyThatPublishesOnlyItsPortIsTooOldAndNotOpenedAgain() {
        needsPeers()
        Rig("portonly/tasty").use { rig ->
            rig.link.connect()
            val state = rig.awaitState { it is RemoteTastyState.OpenFailed }
            say("bare port: ${kind(state)}")
            assertEquals(RemoteTastyState.OpenFailed(OpenProblem.TooOld(TooOld.PORT_ONLY_DISCOVERY)), state)
            for (reason in ReopenReason.entries) rig.connections.notifyOwners(SshNotice.CanReopen(reason))
            rig.link.refresh()
            Thread.sleep(2000)
            assertEquals(state, rig.link.state.value)
            assertEquals(1, rig.opens.get())
            assertFalse(rig.record.exists())
        }
    }

    @Test
    fun aTastyThatAnswersWithAV1AckIsTooOldAndItsTokenIsNotShown() {
        needsPeers()
        Rig("v1ack/tasty").use { rig ->
            rig.link.connect()
            val state = rig.awaitState { it is RemoteTastyState.OpenFailed }
            say("v1 ACK: ${kind(state)}")
            assertEquals(RemoteTastyState.OpenFailed(OpenProblem.TooOld(TooOld.V1_ACK)), state)
            for (reason in ReopenReason.entries) rig.connections.notifyOwners(SshNotice.CanReopen(reason))
            Thread.sleep(2000)
            assertEquals(1, rig.opens.get())
            checkTokenNotShown(rig, "$fakeDir/v1ack/rec", listOf(state))
        }
    }

    @Test
    fun aChangedKeyKeepsTheRecordUntilTheUserTakesTheNewOne() {
        needsPeers()
        Rig("record/tasty").use { rig ->
            // A device ID that is a valid ed25519 key and not the stand-in's: the base point.
            val old = "58" + "66".repeat(31)
            rig.entry.net.reregisterPeer(rig.profile.id, old)
            rig.link.connect()
            val state = rig.awaitState { it is RemoteTastyState.OpenFailed }
            say("changed key: ${kind(state)}")
            val problem = (state as RemoteTastyState.OpenFailed).problem as OpenProblem.KeyChanged
            assertEquals(old, problem.expected)
            assertEquals(old, rig.entry.peerStore.get(rig.profile.id))
            for (reason in ReopenReason.entries) rig.connections.notifyOwners(SshNotice.CanReopen(reason))
            Thread.sleep(2000)
            assertEquals(1, rig.opens.get())

            rig.link.acceptNewKey(problem.got)
            val after = rig.awaitState { it is RemoteTastyState.Connected && it.overview != OverviewState.Loading }
            assertTrue(kind(after), (after as RemoteTastyState.Connected).overview == OverviewState.RequestsNotOffered)
            assertEquals(problem.got, rig.entry.peerStore.get(rig.profile.id))
        }
    }

    @Test
    fun aTunnelToAnotherTargetThanTheDiscoveryIsATargetMismatch() {
        needsPeers()
        Rig("record/tasty").use { rig ->
            rig.link.connect()
            rig.awaitState { it is RemoteTastyState.Connected && it.overview != OverviewState.Loading }
            // The same alias now reaches the second server while the first link's tunnel is open.
            rig.writeConfig(altPort!!)
            rig.link.connect()
            val state = rig.awaitState { it is RemoteTastyState.OpenFailed }
            say("other target: ${kind(state)}")
            val problem = (state as RemoteTastyState.OpenFailed).problem
            assertTrue(kind(state), problem is OpenProblem.Ssh && problem.cause is SshCause.TargetMismatch)
        }
    }

    @Test
    fun theBackgroundStopsAnOpenTakesBackItsQuestionAndTheForegroundOpensAgain() {
        needsPeers()
        Rig("record/tasty", knownHost = false).use { rig ->
            val questions = Questions()
            rig.prompts.attach(questions)
            rig.link.connect()
            assertTrue(questions.shown.await(30, TimeUnit.SECONDS))
            // The background stage, in the hub's order.
            rig.connections.beginCleanup()
            rig.prompts.follow(AppEvent.Background(2))
            rig.gate.follow(AppEvent.Background(2))
            rig.connections.cancelAll(StopReason.Background)
            rig.connections.endCleanup(nextForeground = false)
            val stopped = rig.awaitState { it is RemoteTastyState.OpenStopped }
            say("background: ${kind(stopped)}, hidden ${questions.hidden.get()}")
            assertEquals(RemoteTastyState.OpenStopped(StopReason.Background), stopped)
            assertTrue(questions.hidden.get() >= 1)

            // The foreground: the host is known now, and the link opens again on the notice.
            val folder = rig.entry.sshFolder
            folder.knownHostsFile.writeText(knownHosts + "\n")
            rig.prompts.follow(AppEvent.Foreground(3))
            rig.gate.follow(AppEvent.Foreground(3))
            rig.connections.admit()
            rig.connections.notifyOwners(SshNotice.CanReopen(ReopenReason.Foreground))
            val again = rig.awaitState { it is RemoteTastyState.Connected && it.overview != OverviewState.Loading }
            say("foreground: ${kind(again)}")
            assertEquals(2, rig.opens.get())
        }
    }

    @Test
    fun aChannelThatComesBackAfterItsOpenStoppedIsEndedAtOnce() {
        needsPeers()
        val ended = CopyOnWriteArrayList<String>()
        val ports = CopyOnWriteArrayList<RequestPort>()
        val late = { real: SshOpenBackend, connections: () -> SshConnections ->
            object : SshOpenBackend by real {
                override fun openRequest(
                    alias: String,
                    name: String,
                    peerName: String,
                    cancel: CancelToken,
                ): RequestPort {
                    val opened = real.openRequest(alias, name, peerName, cancel)
                    // The network changes once the library has opened it, before the hand-over.
                    connections().cancelAll(StopReason.NetworkChanged)
                    return object : RequestPort by opened {
                        override fun finish() {
                            ended += "finish"
                            opened.finish()
                        }

                        override fun close() {
                            ended += "close"
                            opened.close()
                        }
                    }.also { ports += opened }
                }
            }
        }
        Rig("record/tasty", wrap = late).use { rig ->
            val owner = SshOwner { }
            val result = rig.connections.openRequest(owner, rig.profile.id).await()
            say("late: ${result.javaClass.simpleName}")
            assertEquals(StopReason.NetworkChanged, (result as OpenResult.Stopped).reason)
            assertEquals(listOf("finish", "close"), ended.toList())
            // The native handle is freed.
            assertThrows(IllegalStateException::class.java) { ports.single().hasCap("net.request") }
            rig.connections.release(owner)
        }
    }

    private companion object {
        const val TAG = "RemoteTastyPeerTest"
        const val ALIAS = "peer"
        const val KEY = "peer-key"

        /** A data folder no Tasty uses, so the discovery's file fallbacks find nothing. */
        const val NO_DATA_DIR = "remote-tasty-peer-no-data"

        val TOKEN = Regex("\"token\"\\s*:\\s*\"([0-9a-f]{64})\"")

        fun fromHex(hex: String): String =
            String(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), Charsets.UTF_8)
    }
}
