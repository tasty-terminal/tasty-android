package dev.tasty.android.net

import android.content.Context
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.MainActivity
import dev.tasty.android.core.SshProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.LocalNetworkCheck
import uniffi.tasty_net.SshSessionCauseKind
import uniffi.tasty_net.SshSessionRecord
import uniffi.tasty_net.SshSessionStateKind
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Connects to a real SSH server when the run names one with the instrumentation arguments
 * `sshHost`, `sshPort`, `sshUser` and `sshKnownHostsHex` (the server's known hosts line, as hex).
 * The server is to accept the test key [SshKeyFixtures.OPENSSH_PLAIN]. Without them every test is
 * skipped. Nothing here shows a screen to answer: the host key is known beforehand, and the key
 * has no passphrase.
 *
 * Each test has its own objects over a folder of its own ([Rig]): the entry, the SSH folder, the
 * key vault, the profiles, the connections, and for the lifecycle tests its own signals and hub.
 * Nothing of the app's own SSH files, keys or profiles is read or written. The local network
 * permission is granted where a test needs it; a refusal is made with a permission of the test's.
 *
 * The logs and failure messages carry class names, counts, lengths and states only, never text
 * the server sent (messages, paths).
 */
@RunWith(AndroidJUnit4::class)
class SshLiveTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val host = args.getString("sshHost")
    private val port = args.getString("sshPort")
    private val user = args.getString("sshUser")
    private val knownHosts = args.getString("sshKnownHostsHex")?.let(::fromHex)
    private val permission = AndroidLocalNetworkPermission(context)

    @Before
    fun needsAServer() {
        assumeTrue("no SSH server given", host != null && port != null && user != null && knownHosts != null)
    }

    /** One call of the local network check as the library made it. */
    private data class Check(
        val host: String,
        val addr: String?,
        val thread: String,
        val looper: Boolean,
        val user: String?,
        val userSet: Boolean,
    )

    /** The device's permission, or a refusal the test makes while [refuse] holds. */
    private class TestPermission(
        private val real: LocalNetworkPermission,
    ) : LocalNetworkPermission {
        @Volatile var refuse = false

        override fun required(): Boolean = refuse || real.required()

        override fun granted(): Boolean = !refuse && real.granted()
    }

    /** One test's own objects over a folder of its own; [close] ends and removes them. */
    private inner class Rig(
        check: (LocalNetworkGate) -> LocalNetworkCheck = { it },
    ) : AutoCloseable {
        val dir = File(context.cacheDir, "ssh-live-${System.nanoTime()}")
        val testPermission = TestPermission(permission)
        val prompts = SshPromptBroker()
        val gate = LocalNetworkGate(testPermission, ContextCompat.getMainExecutor(context))
        val entry = NetworkEntry.open(File(dir, "keys"), prompts, check(gate))
        val vault = KeyVault(File(dir, "vault"))
        val profiles = SshProfiles(File(dir, "profiles"))
        val profile = setUp(entry.sshFolder, vault, profiles)
        val connections = SshConnections(SshOpenBackendNet({ entry }, vault, profiles), prompts, gate)
        val events = NetEvents(entry.net)
        private val pump = events.start()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val signals = AppSignals.forApp(context)
        private val hub =
            AppSignalHub(
                signals,
                {
                    signals.start()
                    signals.networkAtStart()?.handle
                },
                listOf(prompts::follow, gate::follow),
                HubConnections.of(connections),
                HubScheduler.thread(),
                scope,
                AppSignalHub.GRACE,
                AppSignalHub.SETTLE,
            )

        /** Starts this rig's signals and hub, as the app does at its start. */
        fun startSignals() {
            var started = false
            instrumentation.runOnMainSync { started = hub.start() }
            assertTrue(started)
        }

        override fun close() {
            instrumentation.runOnMainSync { signals.stop() }
            scope.cancel()
            runBlocking { pump.cancelAndJoin() }
            entry.close()
            dir.deleteRecursively()
        }
    }

    /** Writes the Host [ALIAS], the known host and the test key, and adds a profile to [profiles]. */
    private fun setUp(
        folder: SshFolder,
        vault: KeyVault,
        profiles: SshProfiles,
    ): SshProfile {
        folder.prepare()
        folder.writeConfig("Host $ALIAS\n  HostName $host\n  Port $port\n  User $user\n".toByteArray())
        folder.knownHostsFile.writeText(knownHosts + "\n")
        SshKeys(vault, folder).importKey(KEY_NAME, SshKeyFixtures.OPENSSH_PLAIN.toByteArray())
        return profiles.add(ALIAS, listOf(KEY_NAME))
    }

    private fun grantLocalNetwork() {
        if (!permission.required() || permission.granted()) return
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, AndroidLocalNetworkPermission.NAME)
        assertTrue(permission.granted())
    }

    @Test
    fun aLocalNetworkCheckRunsOnTheFirstHop() {
        val checks = CopyOnWriteArrayList<Check>()
        val recording = { gate: LocalNetworkGate ->
            object : LocalNetworkCheck {
                override fun allow(
                    host: String,
                    addr: String?,
                ): Boolean {
                    val env = System.getenv()
                    checks +=
                        Check(
                            host,
                            addr,
                            Thread.currentThread().name,
                            Looper.myLooper() != null,
                            env["USER"],
                            env.containsKey("USER"),
                        )
                    return gate.allow(host, addr)
                }
            }
        }
        Rig(recording).use { rig ->
            rig.gate.follow(AppEvent.Foreground(1))
            rig.connections.admit()
            val owner = SshOwner { }
            // The gate refuses: with no request screen attached it answers no without asking.
            rig.testPermission.refuse = true
            val denied = rig.connections.openSftp(owner, rig.profile.id).await()
            Log.i(TAG, "refused by the gate: ${describe(denied)}")
            val failure = (denied as OpenResult.Failed).failure
            assertTrue(describe(denied), failure is OpenFailure.Ssh && failure.cause is SshCause.LocalNetworkDenied)
            rig.testPermission.refuse = false
            grantLocalNetwork()
            Log.i(TAG, "local network permission required=${permission.required()} granted=${permission.granted()}")
            val opened = rig.connections.openSftp(owner, rig.profile.id).await()
            Log.i(TAG, "with the permission: ${describe(opened)}")
            val handle = (opened as OpenResult.Opened).value
            assertTrue(handle.canonicalize(".") is SftpResult.Ok)
            handle.close()
            rig.connections.release(owner)
            for (check in checks) Log.i(TAG, "check $check")
            assertTrue(checks.size >= 2)
        }
    }

    @Test
    fun backgroundClosesTheHandlesAndForegroundTellsTheOwner() {
        grantLocalNetwork()
        Rig().use { rig ->
            rig.startSignals()
            val notices = LinkedBlockingQueue<SshNotice>()
            val owner = SshOwner { notices.put(it) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val handle = openWhenForeground(rig, owner).value
                notices.clear()
                scenario.moveToState(Lifecycle.State.CREATED)
                assertEquals(SshNotice.Closed(CloseReason.Background), notices.poll(10, TimeUnit.SECONDS))
                assertEquals(SftpResult.Closed(CloseReason.Background), handle.canonicalize("."))
                assertTrue(rig.connections.openHandles.none { it.owner === owner })
                // Opening in the background is refused.
                assertEquals(
                    StopReason.Background,
                    (rig.connections.openSftp(owner, rig.profile.id).await() as OpenResult.Stopped).reason,
                )
                scenario.moveToState(Lifecycle.State.RESUMED)
                assertEquals(SshNotice.CanReopen(ReopenReason.Foreground), notices.poll(10, TimeUnit.SECONDS))
                Log.i(TAG, "background closed the handle and the foreground told the owner")
            }
            rig.connections.release(owner)
        }
    }

    @Test
    fun keyAuthSftpOpensListsAndCloses() {
        grantLocalNetwork()
        Rig().use { rig ->
            rig.startSignals()
            val owner = SshOwner { }
            ActivityScenario.launch(MainActivity::class.java).use {
                val first = openWhenForeground(rig, owner)
                val handle = first.value
                val home = (handle.canonicalize(".") as SftpResult.Ok).value
                val entries = (handle.list(".") as SftpResult.Ok).value
                Log.i(TAG, "home length ${home.length}, ${entries.size} entries")
                assertTrue(home.isNotEmpty())
                val sessions = rig.events.sessions
                val withSftp = { record: SshSessionRecord ->
                    record.state == SshSessionStateKind.OPEN && record.handles.sftp >= 1u
                }
                assertTrue(waitFor { sessions.value.any(withSftp) })
                val session = sessions.value.first(withSftp)
                Log.i(TAG, "session ${session.id} ${session.state} sftp=${session.handles.sftp}")
                handle.close()
                assertTrue(rig.connections.openHandles.none { it.owner === owner })
                // The second open of the same profile reuses the registration.
                val second = openWhenForeground(rig, owner)
                second.value.close()
                val firstMicros = first.ensureNanos / 1000
                val secondMicros = second.ensureNanos / 1000
                Log.i(TAG, "ensure took $firstMicros us (new or kept), then $secondMicros us (kept)")
                rig.connections.release(owner)
                // The same session ends as released by the app.
                val closed =
                    waitFor(30) {
                        sessions.value.any {
                            it.id == session.id &&
                                it.state == SshSessionStateKind.CLOSED &&
                                it.cause?.kind == SshSessionCauseKind.Released
                        }
                    }
                val after = sessions.value.map { "${it.id} ${it.state} ${it.cause?.kind?.javaClass?.simpleName}" }
                Log.i(TAG, "session list after the close (closed=$closed): $after")
                assertTrue(closed)
            }
        }
    }

    private class Opened(
        val value: SftpHandle,
        val ensureNanos: Long,
    )

    /** Opens once the hub applied the foreground: an attempt before that ends with the background. */
    private fun openWhenForeground(
        rig: Rig,
        owner: SshOwner,
    ): Opened {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            val attempt = rig.connections.openSftp(owner, rig.profile.id)
            val result = attempt.await()
            if (result is OpenResult.Opened) return Opened(result.value, attempt.ensureNanos)
            val waiting = result is OpenResult.Stopped && result.reason == StopReason.Background
            check(waiting && System.nanoTime() < end) { "open ended with ${describe(result)}" }
            Thread.sleep(100)
        }
    }

    private fun waitFor(
        seconds: Long = 10,
        condition: () -> Boolean,
    ): Boolean {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (!condition()) {
            if (System.nanoTime() > end) return false
            Thread.sleep(100)
        }
        return true
    }

    private fun describe(result: OpenResult<*>): String =
        when (result) {
            is OpenResult.Opened -> "opened"
            is OpenResult.Stopped -> "stopped ${result.reason}"
            is OpenResult.Failed -> "failed ${describe(result.failure)}"
        }

    /** The failure's class names only: a library message can carry what the server sent. */
    private fun describe(failure: OpenFailure): String =
        when (failure) {
            is OpenFailure.Ssh -> "Ssh ${failure.cause.javaClass.simpleName}"
            is OpenFailure.Sftp -> "Sftp ${failure.failure.javaClass.simpleName}"
            is OpenFailure.Exec -> "Exec ${failure.failure.javaClass.simpleName}"
            is OpenFailure.Setup -> "Setup ${failure.failure.javaClass.simpleName}"
            is OpenFailure.Files -> "Files ${failure.failure.javaClass.simpleName}"
            is OpenFailure.Target -> "Target ${failure.failure.kind}"
            is OpenFailure.ProfileStore -> "ProfileStore ${failure.failure.javaClass.simpleName}"
            OpenFailure.ProfileMissing -> "ProfileMissing"
            OpenFailure.NoSignals -> "NoSignals"
        }

    private companion object {
        const val TAG = "SshLive"
        const val ALIAS = "livebox"
        const val KEY_NAME = "live-test"

        fun fromHex(hex: String): String =
            hex
                .chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
                .toString(Charsets.UTF_8)
    }
}
