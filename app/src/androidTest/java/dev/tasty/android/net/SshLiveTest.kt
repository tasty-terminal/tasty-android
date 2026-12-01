package dev.tasty.android.net

import android.content.Context
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.AppNet
import dev.tasty.android.MainActivity
import dev.tasty.android.core.SshProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import uniffi.tasty_net.LocalNetworkCheck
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
 * The tests run in name order: the first one sees the local network permission not granted on
 * API 37 before it grants it; the later ones need it granted.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class SshLiveTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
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
        return profiles.list().find { it.alias == ALIAS } ?: profiles.add(ALIAS, listOf(KEY_NAME))
    }

    private fun grantLocalNetwork() {
        if (!permission.required() || permission.granted()) return
        InstrumentationRegistry
            .getInstrumentation()
            .uiAutomation
            .grantRuntimePermission(context.packageName, AndroidLocalNetworkPermission.NAME)
        assertTrue(permission.granted())
    }

    @Test
    fun aLocalNetworkCheckRunsOnTheFirstHop() {
        val checks = CopyOnWriteArrayList<Check>()
        val gate = LocalNetworkGate(permission, ContextCompat.getMainExecutor(context))
        gate.follow(AppEvent.Foreground(1))
        val recording =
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
        val dir = File(context.cacheDir, "ssh-live-${System.nanoTime()}")
        val prompts = SshPromptBroker()
        val entry = NetworkEntry.open(File(dir, "keys"), prompts, recording)
        try {
            val vault = KeyVault(File(dir, "vault"))
            val profiles = SshProfiles(File(dir, "profiles"))
            val profile = setUp(entry.sshFolder, vault, profiles)
            val connections = SshConnections(SshOpenBackendNet({ entry }, vault, profiles), prompts, gate)
            connections.admit()
            val owner = SshOwner { }
            Log.i(TAG, "local network permission required=${permission.required()} granted=${permission.granted()}")
            if (permission.required()) {
                assertFalse(permission.granted())
                val denied = connections.openSftp(owner, profile.id).await()
                Log.i(TAG, "without the permission: ${denied.javaClass.simpleName} ${describe(denied)}")
                val failure = (denied as OpenResult.Failed).failure
                assertTrue(failure is OpenFailure.Ssh && failure.cause is SshCause.LocalNetworkDenied)
                grantLocalNetwork()
            }
            val opened = connections.openSftp(owner, profile.id).await()
            Log.i(TAG, "with the permission: ${describe(opened)}")
            val handle = (opened as OpenResult.Opened).value
            assertTrue(handle.canonicalize(".") is SftpResult.Ok)
            handle.close()
            connections.release(owner)
            for (check in checks) Log.i(TAG, "check $check")
            assertTrue(checks.isNotEmpty())
        } finally {
            entry.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun backgroundClosesTheHandlesAndForegroundTellsTheOwner() {
        grantLocalNetwork()
        val net = AppNet.of(context)
        val profile = setUp(SshFolder.forApp(context), KeyVault.forApp(context), SshProfiles.forApp(context))
        val notices = LinkedBlockingQueue<SshNotice>()
        val owner = SshOwner { notices.put(it) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val handle = openWhenForeground(net, owner, profile).value
            notices.clear()
            scenario.moveToState(Lifecycle.State.CREATED)
            assertEquals(SshNotice.Closed(CloseReason.Background), notices.poll(10, TimeUnit.SECONDS))
            assertEquals(SftpResult.Closed(CloseReason.Background), handle.canonicalize("."))
            assertTrue(net.connections.openHandles.none { it.owner === owner })
            // Opening in the background is refused.
            assertEquals(
                StopReason.Background,
                (net.connections.openSftp(owner, profile.id).await() as OpenResult.Stopped).reason,
            )
            scenario.moveToState(Lifecycle.State.RESUMED)
            assertEquals(SshNotice.CanReopen(ReopenReason.Foreground), notices.poll(10, TimeUnit.SECONDS))
            Log.i(TAG, "background closed the handle and the foreground told the owner")
        }
        net.connections.release(owner)
    }

    @Test
    fun keyAuthSftpOpensListsAndCloses() {
        grantLocalNetwork()
        val net = AppNet.of(context)
        val profile = setUp(SshFolder.forApp(context), KeyVault.forApp(context), SshProfiles.forApp(context))
        val owner = SshOwner { }
        ActivityScenario.launch(MainActivity::class.java).use {
            val first = openWhenForeground(net, owner, profile)
            val handle = first.value
            val home = (handle.canonicalize(".") as SftpResult.Ok).value
            val names = (handle.list(".") as SftpResult.Ok).value.map { it.name }
            Log.i(TAG, "home $home, ${names.size} entries")
            assertTrue(home.isNotEmpty())
            val events = checkNotNull(net.events)
            val open = waitFor { events.sessions.value.any { it.state == SshSessionStateKind.OPEN } }
            val during = events.sessions.value.map { "${it.id} ${it.state} ${it.handles}" }
            Log.i(TAG, "session list while open: $during")
            assertTrue(open)
            handle.close()
            assertTrue(net.connections.openHandles.none { it.owner === owner })
            // The second open of the same profile reuses the registration.
            val second = openWhenForeground(net, owner, profile)
            second.value.close()
            Log.i(
                TAG,
                "ensure took ${first.ensureNanos / 1000} us (new or kept), then ${second.ensureNanos / 1000} us (kept)",
            )
            net.connections.release(owner)
            val closed = waitFor(30) { events.sessions.value.none { it.state == SshSessionStateKind.OPEN } }
            val after = events.sessions.value.map { "${it.id} ${it.state} ${it.cause?.kind?.javaClass?.simpleName}" }
            Log.i(TAG, "session list after the close (closed=$closed): $after")
        }
    }

    private class Opened(
        val value: SftpHandle,
        val ensureNanos: Long,
    )

    /** Opens once the hub applied the foreground: an attempt before that ends with the background. */
    private fun openWhenForeground(
        net: AppNet,
        owner: SshOwner,
        profile: SshProfile,
    ): Opened {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            val attempt = net.connections.openSftp(owner, profile.id)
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

    /** The failure's class names only: the library's types may need the native library to print. */
    private fun describe(failure: OpenFailure): String =
        when (failure) {
            is OpenFailure.Ssh -> "Ssh ${failure.cause.javaClass.simpleName}"
            is OpenFailure.Sftp -> "Sftp ${failure.failure.javaClass.simpleName} ${failure.failure.message}"
            is OpenFailure.Exec -> "Exec ${failure.failure.javaClass.simpleName}"
            is OpenFailure.Setup -> "Setup ${failure.failure.javaClass.simpleName} ${failure.failure.message}"
            is OpenFailure.Files -> "Files ${failure.failure.javaClass.simpleName}"
            is OpenFailure.Target -> "Target ${failure.failure.kind}"
            is OpenFailure.ProfileStore -> "ProfileStore ${failure.failure.javaClass.simpleName}"
            OpenFailure.ProfileMissing -> "ProfileMissing"
            OpenFailure.NoSignals -> "NoSignals"
        }

    private companion object {
        const val TAG = "SshLive"
        const val ALIAS = "l1box"
        const val KEY_NAME = "live-test"

        fun fromHex(hex: String): String =
            hex
                .chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
                .toString(Charsets.UTF_8)
    }
}
