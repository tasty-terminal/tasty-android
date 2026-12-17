package dev.tasty.android.net

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.AppNet
import dev.tasty.android.MainActivity
import dev.tasty.android.core.FileChange
import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshProfile
import dev.tasty.android.core.parseWorkspaceOverview
import dev.tasty.android.net.LiveText.Key
import dev.tasty.android.net.LiveText.Label
import dev.tasty.android.net.LiveText.Value
import dev.tasty.android.terminal.RemoteTerminal
import dev.tasty.android.terminal.TerminalStream
import dev.tasty.android.ui.remote.KeyPassphraseHost
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import uniffi.tasty_net.HostKeyQuestionRecord
import uniffi.tasty_net.LocalNetworkCheck
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SshPrompt
import uniffi.tasty_net.SshPurposeInput
import uniffi.tasty_net.SshSessionCauseKind
import uniffi.tasty_net.SshSessionRecord
import uniffi.tasty_net.SshSessionStateKind
import uniffi.tasty_net.SshTargetInput
import java.io.File
import java.security.KeyStore
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Connects to a real SSH server when the run names one with the instrumentation arguments
 * `sshHost`, `sshPort`, `sshUser` and `sshKnownHostsHex` (the server's known hosts line, as hex).
 * The server is to accept the test key [SshKeyFixtures.OPENSSH_PLAIN]. Without them every test
 * that connects is skipped; the app entry gate test and the test of a rig that fails while it is
 * made need no server. A run from cleared app data names `freshAppData=true`, and the gate test
 * then fails instead of being skipped when the state cleared app data gives is not there (the
 * permission not held, no SSH configuration). The server is also to accept
 * [SshKeyFixtures.OPENSSH_LOCKED]: one test leaves the host unknown and names that locked key as a
 * file, and a screen of its own answers the host key and passphrase questions; the other tests
 * know the host beforehand and use a key with no passphrase, but for one that keeps the locked key in
 * the app's key store and answers its passphrase in the activity's popup.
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
        promptOf: (SshPromptBroker) -> SshPrompt,
        setup: Setup,
    ) {
        val dir = closer.add(File(context.cacheDir, "ssh-live-${System.nanoTime()}")) { it.deleteRecursively() }
        val vaultAlias =
            closer.add("tasty-key-vault-live-${System.nanoTime()}") { alias ->
                keyStore().deleteEntry(alias)
            }
        val testPermission = TestPermission(permission)
        val prompts = SshPromptBroker()
        val gate = LocalNetworkGate(testPermission, ContextCompat.getMainExecutor(context))
        val entry =
            closer.add(NetworkEntry.open(File(dir, "keys"), prompts, checkOf(gate), promptOf(prompts))) { it.close() }

        init {
            afterEntry(entry)
        }

        val vault = KeyVault(File(dir, "vault"), vaultAlias)
        val profiles = SshProfiles(File(dir, "profiles"))
        val profile = setUp(entry.sshFolder, vault, profiles, setup)
        val backend = closer.add(SshOpenBackendNet({ entry }, vault, profiles)) { it.close() }

        // Closed before the backend: a handle a failed test left open is closed too.
        val connections =
            closer.add(SshConnections(backend, prompts, gate)) { connections ->
                connections.openHandles.forEach { it.close() }
            }
        val events = NetEvents(entry.net)

        init {
            closer.add(events.start()) { runBlocking { it.cancelAndJoin() } }
        }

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
        promptOf: (SshPromptBroker) -> SshPrompt = { it },
        setup: Setup = Setup.KnownHostAppKey,
        test: (Rig) -> T,
    ): T {
        val appKeyBefore = keyStore().containsAlias(KeyVault.APP_ALIAS)
        val closer = Closer()
        var made: Rig? = null
        try {
            made = Rig(closer, check, afterEntry, promptOf, setup)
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

    /** What a rig's SSH folder holds besides the Host [ALIAS]. */
    private enum class Setup {
        /** The known host and the test key [SshKeyFixtures.OPENSSH_PLAIN] in the app's key store. */
        KnownHostAppKey,

        /** Disposable key placed in the test app cache by the isolated terminal test runner. */
        Interactive,

        /**
         * No known host, so the library asks about the host key, and only the locked key
         * [SshKeyFixtures.OPENSSH_LOCKED] as a file the config names, so it asks for its passphrase.
         */
        UnknownHostLockedFile,

        /** As [KnownHostAppKey], with no `User` line: the open ends with no user name. */
        KnownHostAppKeyNoUser,

        /**
         * The known host and the locked key [SshKeyFixtures.OPENSSH_LOCKED] in the app's key store,
         * so the open asks the passphrase screen of the connections.
         */
        KnownHostLockedAppKey,
    }

    /** Writes the Host [ALIAS] and what [setup] names, and adds a profile to [profiles]. */
    private fun setUp(
        folder: SshFolder,
        vault: KeyVault,
        profiles: SshProfiles,
        setup: Setup,
    ): SshProfile {
        folder.prepare()
        val config = "Host $ALIAS\n  HostName $host\n  Port $port\n  User $user\n"
        return when (setup) {
            Setup.Interactive -> {
                folder.writeConfig(config.toByteArray())
                folder.knownHostsFile.writeText(knownHosts + "\n")
                val key = File(context.cacheDir, "terminal-test-key")
                SshKeys(vault, folder, profiles).importKey(KEY_NAME, key.readBytes())
                profiles.add(ALIAS, listOf(KEY_NAME))
            }

            Setup.KnownHostAppKey -> {
                folder.writeConfig(config.toByteArray())
                folder.knownHostsFile.writeText(knownHosts + "\n")
                SshKeys(vault, folder, profiles).importKey(KEY_NAME, SshKeyFixtures.OPENSSH_PLAIN.toByteArray())
                profiles.add(ALIAS, listOf(KEY_NAME))
            }

            Setup.KnownHostAppKeyNoUser -> {
                folder.writeConfig("Host $ALIAS\n  HostName $host\n  Port $port\n".toByteArray())
                folder.knownHostsFile.writeText(knownHosts + "\n")
                SshKeys(vault, folder, profiles).importKey(KEY_NAME, SshKeyFixtures.OPENSSH_PLAIN.toByteArray())
                profiles.add(ALIAS, listOf(KEY_NAME))
            }

            Setup.KnownHostLockedAppKey -> {
                folder.writeConfig(config.toByteArray())
                folder.knownHostsFile.writeText(knownHosts + "\n")
                SshKeys(vault, folder, profiles).importKey(KEY_NAME, SshKeyFixtures.OPENSSH_LOCKED.toByteArray())
                profiles.add(ALIAS, listOf(KEY_NAME))
            }

            Setup.UnknownHostLockedFile -> {
                val locked = File(folder.dir, LOCKED_FILE)
                locked.writeText(SshKeyFixtures.OPENSSH_LOCKED)
                check(locked.setReadable(false, false) && locked.setReadable(true, true))
                folder.writeConfig((config + "  IdentityFile ${locked.absolutePath}\n").toByteArray())
                profiles.add(ALIAS)
            }
        }
    }

    /** Only for a disposable server with one isolated Tasty terminal, never a user's workspace. */
    @Test
    fun interactiveShellAndWorkspace() {
        needsAServer()
        assumeTrue(args.getString("isolatedTerminal") == "true")
        grantLocalNetwork()
        rig(setup = Setup.Interactive) { rig ->
            rig.gate.follow(AppEvent.Foreground(1))
            rig.connections.admit()
            val profile = rig.profile.id
            val connections = rig.connections
            roundTrip(RemoteTerminal(connections, profile, ALIAS))
            val owner = SshOwner {}
            val request = connections.openRequest(owner, profile).await()
            assertTrue(describe(request), request is OpenResult.Opened)
            val port = (request as OpenResult.Opened).value
            try {
                fun overview() =
                    parseWorkspaceOverview(
                        port.call("workspace.overview", "{}", Duration.ofSeconds(10)),
                    ).workspaces.single()
                val ws = overview()
                val surface = ws.surfaces.single()
                check(surface.kind == "terminal" && !ws.mirror && ws.wsHolder == null && surface.holder == null)
                val instance = checkNotNull(port.instanceId())
                val target =
                    RemoteTerminal(connections, profile, ALIAS) { cols, rows ->
                        WorkspaceTarget(instance, ws.id, surface.id, cols, rows)
                    }
                roundTrip(target) {
                    val active = overview()
                    assertTrue(active.wsHolder != null && active.wsHolder == active.surfaces.single().holder)
                }
                assertTrue(waitFor { overview().wsHolder == null })
            } finally {
                port.finish()
                port.close()
                connections.release(owner)
            }
            assertTrue(waitFor { connections.openHandles.isEmpty() })
        }
    }

    private fun roundTrip(
        remote: RemoteTerminal,
        checkAttached: () -> Unit = {},
    ) {
        val output = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val stream = TerminalStream(remote, { output.countDown() }) { ended.countDown() }
        val grid = stream.start(81, 25)
        try {
            assertTrue("waiting for initial terminal bytes", output.await(20, TimeUnit.SECONDS))
            checkAttached()
            val marker = System.nanoTime().toString()
            grid.resize(97u, 31u)
            stream.resize(97, 31)
            // The echoed command cannot satisfy this assertion.
            grid.write("printf 'tasty-%s\\n' '$marker'; stty size\r".encodeToByteArray())
            assertTrue(
                "waiting for remote output and PTY resize",
                waitFor {
                    val lines = grid.snapshot().lines.map { row -> row.joinToString("") { it.text }.trim() }
                    "tasty-$marker" in lines && "31 97" in lines
                },
            )
        } finally {
            stream.stop()
            grid.close()
            assertTrue("stream did not shut down", ended.await(10, TimeUnit.SECONDS))
        }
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
                assertTrue(rig.connections.openHandles.none { open -> open.owner === owner })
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

    /** Records each question the library asks, then hands it to the broker. */
    private class RecordingPrompt(
        private val broker: SshPromptBroker,
        private val calls: MutableList<List<Pair<Key, Value>>>,
    ) : SshPrompt by broker {
        private fun record(
            kind: String,
            answered: Boolean,
        ) {
            val thread = Thread.currentThread()
            calls +=
                listOf(
                    Key.Kind to Value.of(Asked.valueOf(kind)),
                    Key.ThreadName to Value.of(thread),
                    Key.Looper to Value.of(Looper.myLooper() != null),
                    Key.Answered to Value.of(answered),
                )
        }

        override fun passphrase(keyFile: String): String? =
            broker.passphrase(keyFile).also { record(Asked.Passphrase.name, it != null) }

        override fun confirmHostKey(question: HostKeyQuestionRecord): Boolean =
            broker.confirmHostKey(question).also { record(Asked.HostKey.name, it) }
    }

    private enum class Asked { Passphrase, HostKey }

    @Test
    fun questionsRoundTripThroughTheScreenOnTheLibrarysThread() {
        needsAServer()
        grantLocalNetwork()
        val calls = CopyOnWriteArrayList<List<Pair<Key, Value>>>()
        val recording = { broker: SshPromptBroker -> RecordingPrompt(broker, calls) }
        rig(promptOf = recording, setup = Setup.UnknownHostLockedFile) { rig ->
            rig.startSignals()
            val shown = CopyOnWriteArrayList<String>()
            val trust = AtomicBoolean(false)
            // Answers on the screen thread while the show runs: the broker holds the answer until
            // the show ended, then hands it on.
            val screen =
                object : SshQuestionScreen {
                    override fun show(question: SshQuestionHandle) {
                        shown += question.question.javaClass.simpleName
                        when (question.question) {
                            is SshQuestion.HostKey -> question.confirm(trust.get())
                            is SshQuestion.Passphrase -> question.answer(LOCKED_PASSPHRASE.toCharArray())
                            else -> question.dismiss()
                        }
                    }

                    override fun hide(question: SshQuestionHandle) {}
                }
            instrumentation.runOnMainSync { rig.prompts.attach(screen) }
            val owner = SshOwner { }
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    // The host key refused: the open ends with an unknown host key, nothing is known.
                    val refused = openOnceForeground(rig, owner)
                    say(Label.Question, Key.Result to Value.of(refused))
                    val failure = (refused as OpenResult.Failed).failure
                    val unknown = failure is OpenFailure.Ssh && failure.cause is SshCause.HostKeyUnknown
                    assertTrue(describe(refused), unknown)
                    assertEquals(
                        0L,
                        rig.entry.sshFolder.knownHostsFile
                            .length(),
                    )
                    trust.set(true)
                    val result = openOnceForeground(rig, owner)
                    say(Label.Question, Key.Result to Value.of(result))
                    for (call in calls) say(Label.Question, *call.toTypedArray())
                    assertTrue(describe(result), result is OpenResult.Opened)
                    (result as OpenResult.Opened).value.close()
                    assertEquals(listOf("HostKey", "Passphrase"), shown.distinct())
                    assertTrue(calls.any { call -> call.contains(Key.Answered to Value.of(false)) })
                    assertTrue(calls.any { call -> call.contains(Key.Kind to Value.of(Asked.HostKey)) })
                    assertTrue(calls.any { call -> call.contains(Key.Kind to Value.of(Asked.Passphrase)) })
                    // The host the screen accepted is now known.
                    assertTrue(
                        rig.entry.sshFolder.knownHostsFile
                            .length() > 0,
                    )
                }
            } finally {
                instrumentation.runOnMainSync { rig.prompts.detach(screen) }
                rig.connections.release(owner)
            }
        }
    }

    /**
     * The locked key is in the app's key store, and the rig's connections ask the activity's own
     * passphrase screen, which draws the popup. The test works the popup as a user does, through
     * the accessibility nodes of the window: Cancel first, which ends the open with no passphrase
     * given, then the passphrase and Unlock, which opens.
     */
    @Test
    fun aLockedAppKeyIsUnlockedInThePassphrasePopup() {
        needsAServer()
        grantLocalNetwork()
        rig(setup = Setup.KnownHostLockedAppKey) { rig ->
            rig.startSignals()
            val owner = SshOwner { }
            try {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    var host: KeyPassphraseHost? = null
                    scenario.onActivity { host = it.passphrases }
                    val screen = checkNotNull(host)
                    rig.connections.passphraseScreen = screen

                    val cancelling = inThePopup(screen) { tap(context.getString(R.string.cancel)) }
                    val refused = openOnceForeground(rig, owner)
                    say(Label.KeyPassphrase, Key.Result to Value.of(refused))
                    cancelling.done()
                    val failure = (refused as OpenResult.Failed).failure
                    val notGiven =
                        failure is OpenFailure.Target &&
                            failure.failure.kind == SshTargetException.Kind.PassphraseRequired
                    assertTrue(describe(refused), notGiven)
                    assertNull(screen.request.value)

                    val unlocking =
                        inThePopup(screen) {
                            type(LOCKED_PASSPHRASE)
                            tap(context.getString(R.string.ssh_unlock))
                        }
                    val opened = openOnceForeground(rig, owner)
                    say(Label.KeyPassphrase, Key.Result to Value.of(opened))
                    unlocking.done()
                    assertTrue(describe(opened), opened is OpenResult.Opened)
                    val handle = (opened as OpenResult.Opened).value
                    assertTrue(handle.canonicalize(".") is SftpResult.Ok)
                    handle.close()
                    assertNull(screen.request.value)
                }
            } finally {
                rig.connections.passphraseScreen = null
                rig.connections.release(owner)
            }
        }
    }

    /** A worker that waits until [screen] shows a request, then works the popup with [act]. */
    private class PopupWork(
        private val worker: Thread,
        private val failure: () -> Throwable?,
    ) {
        /** Waits for the worker and fails with what it failed with. */
        fun done() {
            worker.join(TimeUnit.SECONDS.toMillis(20))
            check(!worker.isAlive) { "the popup was not worked in time" }
            failure()?.let { throw it }
        }
    }

    private fun inThePopup(
        screen: KeyPassphraseHost,
        act: () -> Unit,
    ): PopupWork {
        var failure: Throwable? = null
        val worker =
            thread(name = "popup-test") {
                try {
                    check(waitFor(20) { screen.request.value != null }) { "no passphrase was asked" }
                    act()
                } catch (e: Throwable) {
                    failure = e
                }
            }
        return PopupWork(worker) { failure }
    }

    /** The first node of the app's window that [pick] takes, looked for until it is there. */
    private fun onScreen(
        what: String,
        pick: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        val there =
            waitFor {
                found = instrumentation.uiAutomation.rootInActiveWindow?.let { root -> nodes(root).firstOrNull(pick) }
                found != null
            }
        check(there) { "no $what on screen" }
        return checkNotNull(found)
    }

    private fun nodes(root: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> =
        sequence {
            yield(root)
            for (i in 0 until root.childCount) root.getChild(i)?.let { yieldAll(nodes(it)) }
        }

    /** Taps the button that shows [label]. */
    private fun tap(label: String) {
        var target: AccessibilityNodeInfo? = onScreen("button") { it.text?.toString() == label }
        while (target != null && !target.isClickable) target = target.parent
        val button = checkNotNull(target) { "the button cannot be tapped" }
        assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    /** Sets the text of the popup's hidden field. */
    private fun type(text: String) {
        val field = onScreen("hidden field") { it.isEditable && it.isPassword }
        val arguments =
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments))
    }

    /**
     * Observes `LocalNetworkBlocked`: the app's check answers yes while the device does not hold
     * the permission, so a block can only come from the system. It records what the open gave
     * and asserts only that it is an open or that block: whether the system blocks depends on
     * whether it takes the server for a local network host (the emulator's own network is not
     * the server's). Run from cleared app data on API 37.
     */
    @Test
    fun aConnectionTheSystemBlocksIsLocalNetworkBlocked() {
        needsAServer()
        needsState("the permission applies and is not held", permission.required() && !permission.granted())
        val yes = { _: LocalNetworkGate ->
            object : LocalNetworkCheck {
                override fun allow(
                    host: String,
                    addr: String?,
                ): Boolean = true
            }
        }
        rig(yes) { rig ->
            rig.gate.follow(AppEvent.Foreground(1))
            rig.prompts.follow(AppEvent.Foreground(1))
            rig.connections.admit()
            val owner = SshOwner { }
            val result = rig.connections.openSftp(owner, rig.profile.id).await()
            say(Label.Blocked, Key.Result to Value.of(result))
            val blocked =
                result is OpenResult.Failed &&
                    (result.failure as? OpenFailure.Ssh)?.cause is SshCause.LocalNetworkBlocked
            (result as? OpenResult.Opened)?.value?.close()
            assertTrue(describe(result), blocked || result is OpenResult.Opened)
            rig.connections.release(owner)
        }
    }

    @Test
    fun aMissingUserIsOfferedForTheProfilesOwnBlockAndThenOpens() {
        needsAServer()
        grantLocalNetwork()
        rig(setup = Setup.KnownHostAppKeyNoUser) { rig ->
            rig.startSignals()
            val owner = SshOwner { }
            ActivityScenario.launch(MainActivity::class.java).use {
                val failed = openOnceForeground(rig, owner)
                say(Label.UserName, Key.Result to Value.of(failed))
                val cause = ((failed as OpenResult.Failed).failure as OpenFailure.Ssh).cause
                assertTrue(describe(failed), cause is SshCause.UserRequired)
                val folder = rig.entry.sshFolder
                val before = folder.readConfig()
                val diagnosis = SshDiagnosis.of(rig.connections).run(owner, rig.profile.id, SshPurposeInput.Sftp)
                val after = folder.readConfig()
                val record = (diagnosis as SshDiagnosis.Result.ForTarget).record
                val failedHost = (cause as SshCause.UserRequired).failure.host
                val proposal = UserNameProposal.decide(ALIAS, failedHost, before, record, after)
                say(Label.UserName, Key.Kind to Value.kindOf(proposal))
                val offer = proposal as UserNameProposal.Offer
                assertEquals(FileChange.Published, offer.write(folder, checkNotNull(user)).change)
                // A second write over the same bytes is refused: the config changed.
                assertThrows(SshFileException.Changed::class.java) { offer.write(folder, "other") }
                val opened = openOnceForeground(rig, owner)
                say(Label.UserName, Key.Result to Value.of(opened))
                (opened as OpenResult.Opened).value.close()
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
                assertTrue(rig.connections.openHandles.none { open -> open.owner === owner })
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
                    sessions.value.map { closing ->
                        Value.row(Value.of(closing.id), Value.of(closing.state), Value.kindOf(closing.cause?.kind))
                    }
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
                    error("the rig fails here for the test")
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
                    error("the test fails here with its handle open")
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

    /** One open of the rig's profile, tried again while the app is not yet in the foreground. */
    private fun openOnceForeground(
        rig: Rig,
        owner: SshOwner,
    ): OpenResult<SftpHandle> {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (true) {
            val result = rig.connections.openSftp(owner, rig.profile.id).await()
            val waiting = result is OpenResult.Stopped && result.reason == StopReason.Background
            if (!waiting || System.nanoTime() > end) return result
            Thread.sleep(100)
        }
    }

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
        const val LOCKED_FILE = "live-locked"
        const val LOCKED_PASSPHRASE = "test passphrase"

        fun fromHex(hex: String): String =
            hex
                .chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
                .toString(Charsets.UTF_8)
    }
}
