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
import dev.tasty.android.net.LiveText.Key
import dev.tasty.android.net.LiveText.Label
import dev.tasty.android.net.LiveText.Value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import uniffi.tasty_net.LocalNetworkCheck
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SshSessionCauseKind
import uniffi.tasty_net.SshSessionRecord
import uniffi.tasty_net.SshSessionStateKind
import uniffi.tasty_net.SshTargetInput
import java.io.File
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Connects to a real SSH server when the run names one with the instrumentation arguments
 * `sshHost`, `sshPort`, `sshUser` and `sshKnownHostsHex` (the server's known hosts line, as hex).
 * The server is to accept the test key [SshKeyFixtures.OPENSSH_PLAIN]. Without them every test
 * that connects is skipped; the app entry gate test and the test of a rig that fails while it is
 * made need no server. A run from cleared app data names `freshAppData=true`, and the gate test
 * then fails instead of being skipped when the state cleared app data gives is not there (the
 * permission not held, no SSH configuration). Nothing here shows a screen to answer: the host key
 * is known beforehand, and the key has no passphrase.
 *
 * Each test has its own objects over a folder of its own and a Keystore key of its own ([Rig]):
 * the entry, the SSH folder, the key vault, the profiles, the connections, and for the lifecycle
 * tests its own signals, hub and hub thread; [rig] ends them all and checks that nothing is left.
 * Nothing of the app's own SSH files, keys or profiles is written, and only the app entry gate test
 * reads the app's SSH configuration. The local network permission is granted where a test needs
 * it; a refusal is made with a permission of the test's.
 *
 * The logs and failure messages carry class names, counts, lengths and states only, never text
 * the server sent (messages, paths).
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class SshLiveTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val host = args.getString("sshHost")
    private val port = args.getString("sshPort")
    private val user = args.getString("sshUser")
    private val knownHosts = args.getString("sshKnownHostsHex")?.let(::fromHex)
    private val freshAppData = args.getString("freshAppData") == "true"
    private val permission = AndroidLocalNetworkPermission(context)

    /** Skips a test that connects when the run names no server. */
    private fun needsAServer() {
        assumeTrue("no SSH server given", host != null && port != null && user != null && knownHosts != null)
    }

    /**
     * Skips the test when [holds] is false, or fails it with [why] in a run from cleared app data,
     * where the state is to be there.
     */
    private fun needsState(
        why: String,
        holds: Boolean,
    ) {
        if (freshAppData) assertTrue(why, holds) else assumeTrue(why, holds)
    }

    /** The device's permission, or a refusal the test makes while [refuse] holds. */
    private class TestPermission(
        private val real: LocalNetworkPermission,
    ) : LocalNetworkPermission {
        @Volatile var refuse = false

        override fun required(): Boolean = refuse || real.required()

        override fun granted(): Boolean = !refuse && real.granted()
    }

    /** What a rig made, closed in the reverse order; a failing close does not skip the others. */
    private class Closer {
        private val steps = ArrayDeque<() -> Unit>()

        fun <T> add(
            value: T,
            close: (T) -> Unit,
        ): T = value.also { steps.addFirst { close(it) } }

        fun closeAll() {
            var first: Throwable? = null
            for (step in steps) {
                try {
                    step()
                } catch (e: Throwable) {
                    if (first == null) first = e else first.addSuppressed(e)
                }
            }
            steps.clear()
            first?.let { throw it }
        }
    }

    /**
     * One test's own objects over a folder of its own and a Keystore key of its own ([vaultAlias]).
     * Each part is handed to [closer] as it is made, so a rig whose making fails still ends what it
     * made; [rig] ends them all after the test.
     */
    private inner class Rig(
        closer: Closer,
        checkOf: (LocalNetworkGate) -> LocalNetworkCheck,
        afterEntry: (NetworkEntry) -> Unit,
    ) {
        val dir = closer.add(File(context.cacheDir, "ssh-live-${System.nanoTime()}")) { it.deleteRecursively() }
        val vaultAlias =
            closer.add("tasty-key-vault-live-${System.nanoTime()}") { alias ->
                keyStore().deleteEntry(alias)
            }
        val testPermission = TestPermission(permission)
        val prompts = SshPromptBroker()
        val gate = LocalNetworkGate(testPermission, ContextCompat.getMainExecutor(context))
        val entry = closer.add(NetworkEntry.open(File(dir, "keys"), prompts, checkOf(gate))) { it.close() }

        init {
            afterEntry(entry)
        }

        val vault = KeyVault(File(dir, "vault"), vaultAlias)
        val profiles = SshProfiles(File(dir, "profiles"))
        val profile = setUp(entry.sshFolder, vault, profiles)
        val backend = closer.add(SshOpenBackendNet({ entry }, vault, profiles)) { it.close() }

        // Closed before the backend: a handle a failed test left open is closed too.
        val connections =
            closer.add(SshConnections(backend, prompts, gate)) { connections ->
                connections.openHandles.forEach { it.close() }
            }
        val events = NetEvents(entry.net)
        private val pump = closer.add(events.start()) { runBlocking { it.cancelAndJoin() } }

        // Ended after the signals and the hub's collector: the work posted runs, the timers are dropped.
        val executor =
            closer.add(
                ScheduledThreadPoolExecutor(1).apply { executeExistingDelayedTasksAfterShutdownPolicy = false },
            ) {
                it.shutdown()
                check(it.awaitTermination(10, TimeUnit.SECONDS)) { "the hub's thread did not end" }
            }
        private val scope =
            closer.add(CoroutineScope(SupervisorJob() + Dispatchers.Default)) {
                // Joined, so the hub's collector posts nothing once its thread ends.
                runBlocking { checkNotNull(it.coroutineContext[Job]).cancelAndJoin() }
            }
        private val signals = closer.add(AppSignals.forApp(context)) { instrumentation.runOnMainSync { it.stop() } }
        private val hub =
            AppSignalHub(
                signals,
                {
                    signals.start()
                    signals.networkAtStart()?.handle
                },
                listOf(prompts::follow, gate::follow),
                HubConnections.of(connections),
                HubScheduler.on(executor),
                scope,
                AppSignalHub.GRACE,
                AppSignalHub.SETTLE,
            )

        /**
         * Starts this rig's signals and hub, as the app does at its start, and returns once the
         * hub's thread ran the start's last task, which takes attempts again: an open before it
         * would be refused for the missing signals.
         */
        fun startSignals() {
            var started = false
            instrumentation.runOnMainSync { started = hub.start() }
            assertTrue(started)
            val ran = CountDownLatch(1)
            hub.withAppliedSide { ran.countDown() }
            check(ran.await(10, TimeUnit.SECONDS)) { "the hub's thread did not run the start's tasks" }
        }
    }

    /**
     * Runs [test] with a rig, then ends every part of it. It checks that the rig left nothing: its
     * folder, its Keystore key, its key vault listener and its open handles are gone, and the
     * app's own Keystore key is there exactly when it was before.
     */
    private fun <T> rig(
        check: (LocalNetworkGate) -> LocalNetworkCheck = { it },
        afterEntry: (NetworkEntry) -> Unit = {},
        test: (Rig) -> T,
    ): T {
        val appKeyBefore = keyStore().containsAlias(KeyVault.APP_ALIAS)
        val closer = Closer()
        var made: Rig? = null
        try {
            made = Rig(closer, check, afterEntry)
            return test(made)
        } finally {
            closer.closeAll()
            made?.let { rig ->
                assertFalse(rig.dir.exists())
                assertFalse(keyStore().containsAlias(rig.vaultAlias))
                assertEquals(0, rig.vault.changeListenerCount)
                assertTrue(rig.executor.isTerminated)
                assertEquals(emptyList<SshHandle>(), rig.connections.openHandles)
            }
            assertEquals(appKeyBefore, keyStore().containsAlias(KeyVault.APP_ALIAS))
        }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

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
        needsAServer()
        val checks = CopyOnWriteArrayList<LiveText.Check>()
        val recording = { gate: LocalNetworkGate ->
            object : LocalNetworkCheck {
                override fun allow(
                    host: String,
                    addr: String?,
                ): Boolean {
                    checks +=
                        LiveText.check(
                            host,
                            addr,
                            Thread.currentThread(),
                            Looper.myLooper() != null,
                            System.getenv().containsKey("USER"),
                        )
                    return gate.allow(host, addr)
                }
            }
        }
        rig(recording) { rig ->
            rig.gate.follow(AppEvent.Foreground(1))
            rig.connections.admit()
            val owner = SshOwner { }
            // The gate refuses: with no request screen attached it answers no without asking.
            rig.testPermission.refuse = true
            val denied = rig.connections.openSftp(owner, rig.profile.id).await()
            say(Label.RefusedByTheGate, Key.Result to Value.of(denied))
            val failure = (denied as OpenResult.Failed).failure
            assertTrue(describe(denied), failure is OpenFailure.Ssh && failure.cause is SshCause.LocalNetworkDenied)
            rig.testPermission.refuse = false
            grantLocalNetwork()
            say(
                Label.LocalNetworkPermission,
                Key.Required to Value.of(permission.required()),
                Key.Granted to Value.of(permission.granted()),
            )
            val opened = rig.connections.openSftp(owner, rig.profile.id).await()
            say(Label.WithThePermission, Key.Result to Value.of(opened))
            val handle = (opened as OpenResult.Opened).value
            assertTrue(handle.canonicalize(".") is SftpResult.Ok)
            handle.close()
            rig.connections.release(owner)
            for (check in checks) say(Label.Check, *LiveText.fields(check).toTypedArray())
            assertTrue(checks.size >= 2)
        }
    }

    @Test
    fun backgroundClosesTheHandlesAndForegroundTellsTheOwner() {
        needsAServer()
        grantLocalNetwork()
        rig { rig ->
            rig.startSignals()
            val notices = LinkedBlockingQueue<SshNotice>()
            val owner = SshOwner { notices.put(it) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val handle = openWhenForeground(rig, owner).value
                notices.clear()
                scenario.moveToState(Lifecycle.State.CREATED)
                assertEquals(SshNotice.Closed(CloseReason.Background), notices.poll(10, TimeUnit.SECONDS))
                // Compared without printing the result: a regression would return the server's home.
                val after = handle.canonicalize(".")
                assertTrue("after the background: ${kind(after)}", after == SftpResult.Closed(CloseReason.Background))
                assertTrue(rig.connections.openHandles.none { it.owner === owner })
                // Opening in the background is refused.
                assertEquals(
                    StopReason.Background,
                    (rig.connections.openSftp(owner, rig.profile.id).await() as OpenResult.Stopped).reason,
                )
                scenario.moveToState(Lifecycle.State.RESUMED)
                assertEquals(SshNotice.CanReopen(ReopenReason.Foreground), notices.poll(10, TimeUnit.SECONDS))
                say(Label.BackgroundThenForeground)
            }
            rig.connections.release(owner)
        }
    }

    @Test
    fun keyAuthSftpOpensListsAndCloses() {
        needsAServer()
        grantLocalNetwork()
        rig { rig ->
            rig.startSignals()
            val owner = SshOwner { }
            ActivityScenario.launch(MainActivity::class.java).use {
                val first = openWhenForeground(rig, owner)
                val handle = first.value
                val home = (handle.canonicalize(".") as SftpResult.Ok).value
                val entries = (handle.list(".") as SftpResult.Ok).value
                say(Label.Home, *LiveText.listing(home, entries.size).toTypedArray())
                assertTrue(home.isNotEmpty())
                val sessions = rig.events.sessions
                val withSftp = { record: SshSessionRecord ->
                    record.state == SshSessionStateKind.OPEN && record.handles.sftp >= 1u
                }
                assertTrue(waitFor { sessions.value.any(withSftp) })
                val session = sessions.value.first(withSftp)
                say(
                    Label.Session,
                    Key.Id to Value.of(session.id),
                    Key.State to Value.of(session.state),
                    Key.Sftp to Value.of(session.handles.sftp),
                )
                handle.close()
                assertTrue(rig.connections.openHandles.none { it.owner === owner })
                // The second open of the same profile reuses the registration.
                val second = openWhenForeground(rig, owner)
                second.value.close()
                val firstMicros = first.ensureNanos / 1000
                val secondMicros = second.ensureNanos / 1000
                say(Label.EnsureTimes, Key.First to Value.of(firstMicros), Key.Second to Value.of(secondMicros))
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
                val after =
                    sessions.value.map { Value.row(Value.of(it.id), Value.of(it.state), Value.kindOf(it.cause?.kind)) }
                say(Label.SessionsAfterTheClose, Key.Closed to Value.of(closed), Key.Sessions to Value.list(after))
                assertTrue(closed)
            }
        }
    }

    /**
     * The app's own entry asks the process's gate, in the device's real state where the
     * permission applies and is not held: API 37 on a fresh install, before any grant. Its name
     * sorts first ([FixMethodOrder]), so it runs before the tests here that grant the permission.
     * The open uses a target in the library's memory with no key and a `.local` name, which the
     * library asks the gate about before it looks the name up; the gate answers no, so no name is
     * looked up, no socket is opened and no file is written, and no server is needed. The library
     * reads the app's SSH configuration before the first hop, so the test needs it as a fresh
     * install has it. Where the permission does not apply the test is skipped, in any run. Where it
     * is held or the configuration has entries the test is skipped, unless the run names
     * `freshAppData=true`: then it fails.
     *
     * The hub's thread holds the gate's side for the check: a switch the hub applies meanwhile
     * waits, and comes after the gate is back on the side the hub applied. The test's requester is
     * taken away first, and only when it is still the attached one; then the test checks that it is
     * gone, that the requester attached before is back unless a screen attached another meanwhile,
     * and that the side is back as it was.
     */
    @Test
    fun aFirstCheckOfTheAppEntryAsksTheProcessGate() {
        say(
            Label.AppEntryGate,
            Key.Required to Value.of(permission.required()),
            Key.Granted to Value.of(permission.granted()),
        )
        // Cleared app data does not make the permission apply: a device where it does not is no
        // failure of a fresh run.
        assumeTrue("the permission does not apply", permission.required())
        needsState("the permission is held", !permission.granted())
        val app = AppNet.of(context)
        val asked = LinkedBlockingQueue<Long>()
        val requester =
            LocalNetworkRequester { generation ->
                asked.put(generation)
                app.gate.onRequestResult(generation, false)
            }
        val alias = "tasty-gate-check-${System.nanoTime()}"
        var before: LocalNetworkRequester? = null
        instrumentation.runOnMainSync {
            before = app.gate.attachedRequester
            app.gate.attach(requester)
        }
        val held = CountDownLatch(1)
        val done = CountDownLatch(1)
        val back = CountDownLatch(1)
        var restored: Pair<AppEvent, Boolean>? = null
        var holding = false
        var replaced = false
        var attached: LocalNetworkRequester? = null
        try {
            app.hub.withAppliedSide { side ->
                try {
                    // The side an attempt of the app's connections would give.
                    app.gate.follow(AppEvent.Foreground(Long.MAX_VALUE))
                    held.countDown()
                    done.await(60, TimeUnit.SECONDS)
                } finally {
                    app.gate.follow(side)
                    restored = side to app.gate.inBackground
                    back.countDown()
                }
            }
            holding = true
            check(held.await(10, TimeUnit.SECONDS)) { "the hub's thread did not run" }
            app.gate.beginTurn()
            var entry: NetworkEntry? = null
            try {
                entry = runBlocking { NetworkEntry.forApp(context) }
                // The app's own SSH configuration is read before the first hop: with an entry in
                // it the hop could differ, so the test needs it empty, as on a fresh install.
                val config = entry.sshFolder.configFile
                val lines = if (config.exists()) config.readLines() else emptyList()
                needsState(
                    "the app's SSH configuration has entries",
                    lines.all { it.isBlank() || it.trimStart().startsWith("#") },
                )
                entry.net.setSshTarget(
                    alias,
                    SshTargetInput("tasty@$alias.local", null, null, emptyList(), null, emptyList()),
                )
                val failure = runCatching { entry.net.sftp(alias, null).close() }.exceptionOrNull()
                val cause = (failure as? SftpFailure)?.let(::sshCause)
                say(Label.AppEntryGate, Key.Requests to Value.of(asked.size), Key.Cause to Value.kindOf(cause))
                assertEquals(1, asked.size)
                assertTrue(cause is SshCause.LocalNetworkDenied)
            } finally {
                try {
                    entry?.net?.removeSshTarget(alias)
                } finally {
                    app.gate.endTurn()
                }
            }
        } finally {
            try {
                // Only the test's own requester is taken away: one a screen attached meanwhile stays.
                // What is attached is read in the same main-thread block, so a screen that attaches
                // right after it cannot pass for the restore.
                instrumentation.runOnMainSync {
                    replaced = app.gate.attachedRequester !== requester
                    if (!replaced) {
                        val previous = before
                        if (previous != null) app.gate.attach(previous) else app.gate.detach(requester)
                    }
                    attached = app.gate.attachedRequester
                }
            } finally {
                done.countDown()
                if (holding) check(back.await(10, TimeUnit.SECONDS)) { "the gate's side was not put back" }
            }
        }
        // Back as found: the test's requester is gone, and the one attached before is back unless a
        // screen attached its own meanwhile, which stays; the gate is on the side the hub applied.
        assertTrue(attached !== requester)
        if (!replaced) assertTrue(attached === before)
        val (side, inBackground) = checkNotNull(restored)
        assertEquals(side is AppEvent.Background, inBackground)
    }

    @Test
    fun aRigWhoseMakingFailsEndsWhatItMade() {
        val dirs = {
            context.cacheDir
                .listFiles { file -> file.name.startsWith("ssh-live-") }
                .orEmpty()
                .toSet()
        }
        val before = dirs()
        var made: NetworkEntry? = null
        val thrown =
            runCatching {
                rig(afterEntry = {
                    made = it
                    throw IllegalStateException("the rig fails here for the test")
                }) { }
            }.exceptionOrNull()
        assertEquals("the rig fails here for the test", thrown?.message)
        // Its folder is gone, and the entry it made was closed: its library object is freed.
        assertEquals(before, dirs())
        val entry = checkNotNull(made)
        assertTrue(runCatching { entry.net.settings() }.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun aTestThatFailsWithAHandleOpenLeavesItClosed() {
        needsAServer()
        grantLocalNetwork()
        var opened: SftpHandle? = null
        val thrown =
            runCatching {
                rig { rig ->
                    // No signals and no screen: only the rig would close the handle.
                    rig.connections.admit()
                    val result = rig.connections.openSftp(SshOwner { }, rig.profile.id).await()
                    opened = (result as? OpenResult.Opened)?.value
                    checkNotNull(opened) { "open ended with ${describe(result)}" }
                    throw IllegalStateException("the test fails here with its handle open")
                }
            }.exceptionOrNull()
        // The test's own failure came out, not a check of the rig: the handle was closed for it.
        assertEquals("the test fails here with its handle open", thrown?.message)
        assertEquals(CloseReason.Owner, checkNotNull(opened).closedFor)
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

    /**
     * Writes the line of [label] and [fields] to the log; neither can hold the run's host or user
     * or anything the test got from the server ([LiveText]).
     */
    private fun say(
        label: Label,
        vararg fields: Pair<Key, Value>,
    ) {
        Log.i(TAG, LiveText.line(label, fields.toList()))
    }

    private fun kind(result: SftpResult<*>): String = LiveText.kind(result)

    private fun describe(result: OpenResult<*>): String = LiveText.describe(result)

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
