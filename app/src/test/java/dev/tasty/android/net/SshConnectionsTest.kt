package dev.tasty.android.net

import dev.tasty.android.core.FileChange
import dev.tasty.android.core.ProfileShell
import dev.tasty.android.core.SshProfile
import dev.tasty.android.core.SshProfileException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.DiscoveryFailureKind
import uniffi.tasty_net.ExecEventRecord
import uniffi.tasty_net.ExecFailure
import uniffi.tasty_net.ExitRecord
import uniffi.tasty_net.HandshakeFailure
import uniffi.tasty_net.SftpEntryRecord
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpMetadataRecord
import uniffi.tasty_net.SshFailure
import uniffi.tasty_net.SshInspectionRecord
import uniffi.tasty_net.SshPurposeInput
import uniffi.tasty_net.TooOld
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The rules of the one SSH open boundary, with the real question broker and a fake backend that
 * records every call. Nothing here loads the native library: the library's values are made with
 * their generated constructors and only their class names are compared.
 */
class SshConnectionsTest {
    private val log = CopyOnWriteArrayList<String>()

    private inner class Token(
        val number: Int,
    ) : CancelToken {
        val cancels = AtomicInteger()
        val closes = AtomicInteger()

        override fun cancel() {
            cancels.incrementAndGet()
            log += "cancel $number"
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private inner class Reader(
        val name: String,
    ) : ReaderPort {
        /** The calls that reached this port, closes not counted. */
        val calls = AtomicInteger()

        override fun read(maxLen: ULong): ByteArray = ByteArray(0).also { calls.incrementAndGet() }

        override fun readAt(
            offset: ULong,
            len: ULong,
        ): ByteArray = ByteArray(0).also { calls.incrementAndGet() }

        override fun metadata(): SftpMetadataRecord {
            calls.incrementAndGet()
            throw SftpFailure.NotFound()
        }

        /** Runs inside the force close, before it returns. */
        @Volatile var onForceClose: () -> Unit = {}

        override fun forceClose() {
            log += "$name forceClose"
            onForceClose()
        }

        override fun close() {
            log += "$name close"
        }
    }

    private inner class Sftp(
        val name: String,
    ) : SftpPort {
        @Volatile var onList: () -> List<SftpEntryRecord> = { emptyList() }

        /** The readers the default [onOpenRead] made. */
        val readers = CopyOnWriteArrayList<Reader>()

        @Volatile var onOpenRead: () -> ReaderPort = { Reader("$name.reader").also { readers += it } }

        @Volatile var failForceClose = false

        /** Runs inside the force close, before it returns. */
        @Volatile var onForceClose: () -> Unit = {}

        /** The calls that reached this port, closes not counted. */
        val calls = AtomicInteger()

        override fun canonicalize(path: String): String = "/home/test".also { calls.incrementAndGet() }

        override fun list(path: String): List<SftpEntryRecord> = onList().also { calls.incrementAndGet() }

        override fun stat(path: String): SftpMetadataRecord = throw SftpFailure.NotFound()

        override fun lstat(path: String): SftpMetadataRecord = throw SftpFailure.NotFound()

        override fun readLink(path: String): String = "target"

        override fun readAll(
            path: String,
            limit: ULong,
        ): ByteArray = ByteArray(0)

        override fun readAt(
            path: String,
            offset: ULong,
            len: ULong,
        ): ByteArray = ByteArray(0)

        override fun openRead(path: String): ReaderPort {
            calls.incrementAndGet()
            return onOpenRead()
        }

        override fun forceClose() {
            log += "$name forceClose"
            onForceClose()
            if (failForceClose) error("force close failed for the test")
        }

        override fun close() {
            log += "$name close"
        }
    }

    private inner class Exec(
        val name: String,
    ) : ExecPort {
        val events = LinkedBlockingQueue<ExecEventRecord>()

        /** What a read returns; the queued events by default. */
        @Volatile var onNext: () -> ExecEventRecord? = { events.poll() }

        @Volatile var failForceClose = false

        /** The calls that reached this port, closes not counted. */
        val calls = AtomicInteger()

        override fun next(timeout: Duration?): ExecEventRecord? {
            calls.incrementAndGet()
            return onNext()
        }

        override fun wait(timeout: Duration?): ExitRecord? = null

        override fun writeStdin(bytes: ByteArray) = Unit

        override fun closeStdin() = Unit

        override fun forceClose() {
            log += "$name forceClose"
            if (failForceClose) error("not closed by the app")
        }

        override fun close() {
            log += "$name close"
        }
    }

    private inner class Request(
        val name: String,
    ) : RequestPort {
        override fun hasCap(name: String): Boolean = true

        override fun call(
            method: String,
            paramsJson: String,
            timeout: Duration,
        ): String = error("these tests make no calls")

        override fun finish() {
            log += "$name finish"
        }

        override fun close() {
            log += "$name close"
        }
    }

    private inner class Backend : SshOpenBackend {
        val profiles = HashMap<String, SshProfile>()
        val stamps = HashMap<String, RegistrationStamp>()
        val tokens = CopyOnWriteArrayList<Token>()
        val sftps = CopyOnWriteArrayList<Sftp>()
        val execs = CopyOnWriteArrayList<Exec>()

        @Volatile var onEnsure: (SshProfile, (String) -> CharArray?) -> String = { profile, _ -> profile.alias }

        /** The bare-port target ensure names for an alias. */
        @Volatile var portOnly: (String) -> String? = { SshTargets.portOnlyAliasOf(it) }

        /** Runs in each request open after [onOpen]; it may throw the open's failure. */
        @Volatile var onRequest: (String) -> Unit = {}

        val requests = CopyOnWriteArrayList<Request>()

        @Volatile var onOpen: (String, Token) -> Unit = { _, _ -> }

        /** Runs after ensure made its registration, before it returns. */
        @Volatile var afterEnsure: () -> Unit = {}

        @Volatile var profileFailure: SshProfileException? = null

        @Volatile var forgetFailure: Exception? = null

        /** Runs inside prepare, after it logged. */
        @Volatile var onPrepare: () -> Unit = {}

        override fun prepare() {
            log += "prepare"
            onPrepare()
        }

        /** Runs inside profile, after it logged. */
        @Volatile var onProfile: () -> Unit = {}

        override fun profile(id: String): SshProfile? {
            log += "profile $id"
            onProfile()
            profileFailure?.let { throw it }
            return profiles[id]?.copy()
        }

        override fun ensure(
            profile: SshProfile,
            passphrase: (keyName: String) -> CharArray?,
        ): Registered {
            log += "ensure ${profile.alias}"
            val alias = onEnsure(profile, passphrase)
            val stamp = RegistrationStamp()
            synchronized(stamps) { stamps[profile.id] = stamp }
            afterEnsure()
            return Registered(alias, stamp, emptyList(), portOnly(alias))
        }

        /** Runs inside currentStamp, which the connections call in their lock. */
        @Volatile var onCurrentStamp: () -> Unit = {}

        override fun currentStamp(profileId: String): RegistrationStamp? {
            onCurrentStamp()
            return synchronized(stamps) { stamps[profileId] }
        }

        override fun forget(profileId: String): Boolean {
            log += "forget $profileId"
            forgetFailure?.let { throw it }
            return synchronized(stamps) { stamps.remove(profileId) != null }
        }

        override fun newCancel(): CancelToken = Token(tokens.size + 1).also { tokens += it }

        override fun openTerminal(
            alias: String,
            profileId: String,
            target: TerminalTarget,
            cancel: CancelToken,
        ): TerminalPort {
            log += "terminal $alias profile=$profileId attempts=${prompts.runningAttempts}"
            onOpen(alias, cancel as Token)
            return object : TerminalPort {
                override fun read(): ByteArray? = null

                override fun send(bytes: ByteArray) = Unit

                override fun resize(
                    cols: Int,
                    rows: Int,
                ) = Unit

                override fun stop() {
                    log += "terminal stop"
                }

                override fun close() {
                    log += "terminal close"
                }
            }
        }

        override fun openSftp(
            alias: String,
            cancel: CancelToken,
        ): SftpPort {
            log += "openSftp $alias attempts=${prompts.runningAttempts}"
            onOpen(alias, cancel as Token)
            return Sftp("sftp${sftps.size + 1}").also { sftps += it }
        }

        override fun openExec(
            alias: String,
            command: String,
            closeStdin: Boolean,
            cancel: CancelToken,
        ): ExecPort {
            log += "openExec $alias $command attempts=${prompts.runningAttempts}"
            onOpen(alias, cancel as Token)
            return Exec("exec${execs.size + 1}").also { execs += it }
        }

        override fun openRequest(
            alias: String,
            name: String,
            peerName: String,
            cancel: CancelToken,
        ): RequestPort {
            log += "openRequest $alias name=$name peer=$peerName attempts=${prompts.runningAttempts}"
            onOpen(alias, cancel as Token)
            onRequest(alias)
            return Request("request${requests.size + 1}").also { requests += it }
        }

        override fun inspect(
            alias: String?,
            purpose: SshPurposeInput,
        ): SshInspectionRecord = throw UnsupportedOperationException("not in these tests")

        /** Changes the stamp of [id], as a new registration by someone else does. */
        fun reregister(id: String) = synchronized(stamps) { stamps[id] = RegistrationStamp() }
    }

    private class Screen : SshQuestionScreen {
        val shown = LinkedBlockingQueue<SshQuestionHandle>()

        override fun show(question: SshQuestionHandle) = shown.put(question)

        override fun hide(question: SshQuestionHandle) = Unit
    }

    private class Passphrases : PassphraseScreen {
        val shown = LinkedBlockingQueue<PassphraseRequest>()
        val hidden = LinkedBlockingQueue<PassphraseRequest>()

        override fun show(request: PassphraseRequest) = shown.put(request)

        override fun hide(request: PassphraseRequest) = hidden.put(request)
    }

    private class FakeClock : SshPromptBroker.Clock {
        val now = AtomicLong(0)

        override fun nanoTime(): Long = now.get()
    }

    /** Keeps the timers it is given; the test runs them. */
    private class FakeTimer : SshTimer {
        class Task(
            val delay: Duration,
            private val task: () -> Unit,
        ) {
            @Volatile var cancelled = false

            fun run() = task()
        }

        val tasks = CopyOnWriteArrayList<Task>()

        override fun schedule(
            delay: Duration,
            task: () -> Unit,
        ): () -> Unit {
            val scheduled = Task(delay, task)
            tasks += scheduled
            return { scheduled.cancelled = true }
        }
    }

    private class Store(
        val result: ProfileSave,
    ) : ProfileStore {
        @Volatile var during: () -> Unit = {}

        override fun rename(
            id: String,
            alias: String,
        ): ProfileSave = result.also { during() }

        override fun update(profile: SshProfile): ProfileSave = result.also { during() }

        override fun remove(id: String): ProfileSave = result.also { during() }

        /** The IDs [usersOfKey] gives, read each time. */
        @Volatile var users: List<String> = emptyList()

        override fun usersOfKey(name: String): List<String> = users

        override fun dropKeyName(name: String): ProfileSave = result.also { during() }
    }

    /** Key files whose steps give the results set here, or throw [failing] once. */
    private class Keys : KeyFiles {
        val calls = CopyOnWriteArrayList<String>()

        @Volatile var key: KeyVault.Removal = KeyVault.Removal.Removed

        @Volatile var publicKey: FileChange = FileChange.Published

        /** The step that throws the next time it runs: "key" or "public". */
        @Volatile var failing: String? = null

        override fun deleteKey(name: String): KeyVault.Removal {
            calls += "key $name"
            if (failing == "key") {
                failing = null
                error("keystore")
            }
            return key
        }

        override fun deletePublicKey(name: String): FileChange {
            calls += "public $name"
            if (failing == "public") {
                failing = null
                error("disk")
            }
            return publicKey
        }
    }

    private val notices = CopyOnWriteArrayList<SshNotice>()
    private val owner = SshOwner { notices += it }
    private val other = SshOwner { }
    private val threads = Executors.newCachedThreadPool()
    private val screenThread = Executors.newSingleThreadExecutor()
    private val prompts = SshPromptBroker(SshPromptBroker.Clock.SYSTEM, { false }, screenThread)
    private val backend = Backend()
    private val turnBegins = AtomicInteger()
    private val turnEnds = AtomicInteger()

    // The turns' begins and ends and the prepares, in the order they came, and whether each turn
    // call was made in the connections' lock.
    private val order = CopyOnWriteArrayList<String>()
    private val turnCallsInLock = CopyOnWriteArrayList<Boolean>()

    private val turns =
        object : AttemptTurns {
            override fun begin() {
                order += "begin"
                turnCallsInLock += connections.lockHeld
                turnBegins.incrementAndGet()
            }

            override fun end() {
                order += "end"
                turnCallsInLock += connections.lockHeld
                turnEnds.incrementAndGet()
            }
        }
    private val timer = FakeTimer()

    // Typed: the turns above read it.
    private val connections: SshConnections =
        SshConnections(backend, prompts, turns, SshPromptBroker.Clock.SYSTEM, timer)

    init {
        backend.profiles["p1"] = SshProfile("p1", "box", emptyList(), ProfileShell.AUTO, SshProfiles.NO_DISCOVERY)
        backend.profiles["p2"] = SshProfile("p2", "other", emptyList(), ProfileShell.AUTO, SshProfiles.NO_DISCOVERY)
        connections.admit()
    }

    @After
    fun stopThreads() {
        threads.shutdownNow()
        screenThread.shutdownNow()
    }

    private fun <T> run(attempt: SshConnections.Attempt<T>): Future<OpenResult<T>> =
        threads.submit<OpenResult<T>> {
            attempt.await()
        }

    private fun <T> Future<OpenResult<T>>.result(): OpenResult<T> = get(5, TimeUnit.SECONDS)

    private fun <T> OpenResult<T>.opened(): T = (this as OpenResult.Opened<T>).value

    private fun OpenResult<*>.stop(): StopReason? = (this as? OpenResult.Stopped)?.reason

    private fun OpenResult<*>.failure(): OpenFailure? = (this as? OpenResult.Failed)?.failure

    /** Makes the next opens block until [release] counts down; [entered] counts down when one is inside. */
    private fun blockOpens(
        entered: CountDownLatch,
        release: CountDownLatch,
    ) {
        backend.onOpen = { _, _ ->
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "not released" }
        }
    }

    private fun waitFor(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < end) { "timed out" }
            Thread.sleep(10)
        }
    }

    /** Runs [body] on a daemon thread, so a thread a regression leaves stuck does not keep the test JVM. */
    private fun daemon(body: () -> Unit): Thread =
        Thread(body).apply {
            isDaemon = true
            start()
        }

    @Test
    fun everyOpenRunsTheStepsInOrder() {
        val handle = connections.openSftp(owner, "p1").await().opened()
        assertEquals(listOf("prepare", "profile p1", "ensure box", "openSftp box attempts=1"), log.toList())
        assertEquals(listOf(handle), connections.openHandles)
        assertEquals(1, backend.tokens.size)
        val token = backend.tokens.single()
        assertEquals(1, token.closes.get())
        assertEquals(0, connections.attemptCount)
        assertEquals(1, turnEnds.get())
    }

    @Test
    fun theFfiOpenRunsInsideTheBrokerAttempt() {
        connections.openExec(owner, "p1", "git status", LIMIT).await().opened()
        assertEquals("openExec box git status attempts=1", log.last())
        assertEquals(0, prompts.runningAttempts)
    }

    @Test
    fun theOpenUsesTheRegistrationEnsureReturned() {
        // The alias changed while the keys were made: ensure registered and returned the new one.
        backend.onEnsure = { _, _ -> "box-2" }
        connections.openSftp(owner, "p1").await().opened()
        assertEquals("openSftp box-2 attempts=1", log.last())
    }

    @Test
    fun aStampChangeBeforeHandOverClosesTheHandle() {
        backend.onOpen = { _, _ -> backend.reregister("p1") }
        val result = connections.openSftp(owner, "p1").await()
        assertEquals(StopReason.RegistrationChanged, result.stop())
        assertEquals(listOf("sftp1 forceClose", "sftp1 close"), log.takeLast(2))
        assertEquals(emptyList<SshHandle>(), connections.openHandles)
    }

    @Test
    fun aStampChangeBeforeTheOpenOpensNothing() {
        // The stamp ensure returned is replaced before step 5 looks.
        backend.afterEnsure = { backend.reregister("p1") }
        val result = connections.openSftp(owner, "p1").await()
        assertEquals(StopReason.RegistrationChanged, result.stop())
        assertTrue(log.none { it.startsWith("openSftp") })
    }

    @Test
    fun aRenameWhileAskingDropsTheHandle() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockOpens(entered, release)
        val opening = run(connections.openSftp(owner, "p1"))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        // A rename through the boundary while the open waits for an answer.
        val store = Store(ProfileSave.Published)
        val save = threads.submit<ProfileSave> { connections.renameProfile(store, "p1", "box-3") }
        assertSame(ProfileSave.Published, save.get(5, TimeUnit.SECONDS))
        release.countDown()
        assertEquals(StopReason.ProfileChanged, opening.result().stop())
        val token = backend.tokens.single()
        assertEquals(1, token.cancels.get())
        assertEquals(emptyList<SshHandle>(), connections.openHandles)
        assertTrue(log.contains("sftp1 close"))
    }

    @Test
    fun ensureFailuresAndProfileFailuresAreShown() {
        backend.profileFailure = SshProfileException.BadFile("for the test")
        assertTrue(connections.openSftp(owner, "p1").await().failure() is OpenFailure.ProfileStore)
        backend.profileFailure = null
        assertSame(OpenFailure.ProfileMissing, connections.openSftp(owner, "none").await().failure())
        backend.onEnsure = { profile, _ -> throw SshTargetException(SshTargetException.Kind.KeyMissing, profile.alias) }
        val target = connections.openSftp(owner, "p1").await().failure()
        assertEquals(SshTargetException.Kind.KeyMissing, (target as OpenFailure.Target).failure.kind)
    }

    @Test
    fun openShowsAProfileStoreFailure() {
        backend.profileFailure = SshProfileException.Io("for the test")
        val failure = connections.openExec(owner, "p1", "git log", LIMIT).await().failure()
        assertTrue(failure is OpenFailure.ProfileStore && failure.failure is SshProfileException.Io)
        assertTrue(log.none { it.startsWith("ensure") })
    }

    @Test
    fun theLibraryFailuresArePlacedBySshCause() {
        val auth = SshFailure.AuthFailed("me", "box", listOf("publickey"), emptyList())
        backend.onOpen = { _, _ -> throw SftpFailure.Ssh(auth) }
        val ssh = connections.openSftp(owner, "p1").await().failure()
        assertTrue(ssh is OpenFailure.Ssh && ssh.cause is SshCause.AuthFailed)
        backend.onOpen = { _, _ -> throw SftpFailure.SubsystemUnavailable() }
        val sftp = connections.openSftp(owner, "p1").await().failure()
        assertTrue(sftp is OpenFailure.Sftp && sftp.failure is SftpFailure.SubsystemUnavailable)
        backend.onOpen = { _, _ -> throw ExecFailure.ChannelTimeout(Duration.ofSeconds(30)) }
        val exec = connections.openExec(owner, "p1", "git status", LIMIT).await().failure()
        assertTrue(exec is OpenFailure.Exec && exec.failure is ExecFailure.ChannelTimeout)
    }

    @Test
    fun oneAttemptAtATime() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockOpens(entered, release)
        val first = connections.openSftp(owner, "p1")
        val opening = run(first)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val second = connections.openSftp(other, "p2")
        val behind = run(second)
        waitFor { second.status.value == AttemptStatus.Waiting(first.info) }
        // Its thread waits in line: it prepares nothing while the first holds the turn.
        waitFor { connections.lineWaits >= 1 }
        assertEquals(1, log.count { it == "prepare" })
        backend.onOpen = { _, _ -> }
        release.countDown()
        opening.result().opened()
        behind.result().opened()
        assertEquals(2, log.count { it == "prepare" })
        assertEquals(
            listOf("openSftp box attempts=1", "openSftp other attempts=1"),
            log.filter { it.startsWith("openSftp") },
        )
    }

    @Test
    fun aQueuedCancelDoesNotWithdraw() {
        val screen = Screen()
        prompts.attach(screen)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val answered = LinkedBlockingQueue<String>()
        backend.onOpen = { _, _ ->
            // The library asks on a thread of its own while the open waits.
            threads.submit { answered.put(prompts.password("me", "box") ?: "none") }
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val first = connections.openSftp(owner, "p1")
        val opening = run(first)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val question = checkNotNull(screen.shown.poll(5, TimeUnit.SECONDS))
        val second = connections.openSftp(other, "p2")
        val behind = run(second)
        second.cancel()
        assertEquals(StopReason.UserCancel, behind.result().stop())
        // The question of the attempt ahead is still there: only its own wait ended.
        assertSame(question.question, prompts.shownQuestion)
        assertEquals(0, backend.tokens[0].cancels.get())
        assertEquals(0, backend.tokens[1].cancels.get())
        assertEquals(1, backend.tokens[1].closes.get())
        release.countDown()
        opening.result().opened()
        assertEquals("none", answered.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun onlyTheTurnHolderWithdraws() {
        val screen = Screen()
        prompts.attach(screen)
        val entered = CountDownLatch(1)
        val answered = LinkedBlockingQueue<String>()
        val cancelled = CountDownLatch(1)
        backend.onOpen = { _, token ->
            threads.submit { answered.put(prompts.password("me", "box") ?: "none") }
            entered.countDown()
            // The library ends the open once the attempt's handle is cancelled.
            while (token.cancels.get() == 0) Thread.sleep(5)
            cancelled.countDown()
            throw SftpFailure.Cancelled()
        }
        val first = connections.openSftp(owner, "p1")
        val opening = run(first)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        checkNotNull(screen.shown.poll(5, TimeUnit.SECONDS))
        val second = connections.openSftp(other, "p2")
        val behind = run(second)
        waitFor { second.status.value == AttemptStatus.Waiting(first.info) }
        // The screen behind cancels the attempt ahead.
        backend.onOpen = { _, _ -> }
        second.cancelAhead(first.info)
        assertEquals("none", answered.poll(5, TimeUnit.SECONDS))
        assertNull(prompts.shownQuestion)
        assertEquals(StopReason.UserCancel, opening.result().stop())
        behind.result().opened()
    }

    @Test
    fun aCancelledAttemptShowsNoFailure() {
        val entered = CountDownLatch(1)
        backend.onOpen = { _, token ->
            entered.countDown()
            while (token.cancels.get() == 0) Thread.sleep(5)
            throw SftpFailure.Ssh(SshFailure.TimedOut("box", Duration.ofSeconds(10)))
        }
        val attempt = connections.openSftp(owner, "p1")
        val opening = run(attempt)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        attempt.cancel()
        assertEquals(StopReason.UserCancel, opening.result().stop())
    }

    @Test
    fun aCancelBeforeEnsureEndsThePassphraseWait() {
        val screen = Passphrases()
        connections.passphraseScreen = screen
        val thrown = LinkedBlockingQueue<Throwable>()
        backend.onEnsure = { profile, passphrase ->
            try {
                passphrase("locked")
            } catch (e: Throwable) {
                thrown.put(e)
                throw e
            }
            profile.alias
        }
        val attempt = connections.openSftp(owner, "p1")
        val opening = run(attempt)
        val request = checkNotNull(screen.shown.poll(5, TimeUnit.SECONDS))
        assertEquals("locked", request.keyName)
        // The cancel comes once the attempt waits for the answer, not before it looked.
        waitFor { connections.passphraseWaits >= 1 }
        attempt.cancel()
        assertEquals(StopReason.UserCancel, opening.result().stop())
        assertTrue(thrown.poll(5, TimeUnit.SECONDS) is java.util.concurrent.CancellationException)
        assertSame(request, screen.hidden.poll(5, TimeUnit.SECONDS))
        // An answer after the end is cleared and dropped.
        val late = "late".toCharArray()
        request.answer(late)
        assertTrue(late.all { it == '\u0000' })
    }

    @Test
    fun aPassphraseIsHandedOnAndADismissIsNone() {
        val screen = Passphrases()
        connections.passphraseScreen = screen
        val got = LinkedBlockingQueue<String>()
        backend.onEnsure = { profile, passphrase ->
            got.put(passphrase("k")?.let { String(it) } ?: "null")
            profile.alias
        }
        val first = run(connections.openSftp(owner, "p1"))
        screen.shown.poll(5, TimeUnit.SECONDS)!!.answer("secret".toCharArray())
        first.result().opened()
        assertEquals("secret", got.poll())
        val second = run(connections.openSftp(owner, "p1"))
        screen.shown.poll(5, TimeUnit.SECONDS)!!.dismiss()
        second.result().opened()
        assertEquals("null", got.poll())
        // With no screen a locked key gets no passphrase.
        connections.passphraseScreen = null
        connections.openSftp(owner, "p1").await().opened()
        assertEquals("null", got.poll())
    }

    @Test
    fun aPassphraseHandedOnIsAskedAgainOnTheNextScreen() {
        val relay = PassphraseRelay()
        connections.passphraseScreen = relay
        val got = LinkedBlockingQueue<String>()
        backend.onEnsure = { profile, passphrase ->
            got.put(passphrase("k")?.let { String(it) } ?: "null")
            profile.alias
        }
        val first = Passphrases()
        relay.attach(first)
        val opening = run(connections.openSftp(owner, "p1"))
        val request = checkNotNull(first.shown.poll(5, TimeUnit.SECONDS))
        waitFor { connections.passphraseWaits >= 1 }
        relay.handOver(first)
        assertSame(request, first.hidden.poll(5, TimeUnit.SECONDS))
        assertSame(request, relay.request)
        val next = Passphrases()
        relay.attach(next)
        assertSame(request, next.shown.poll(5, TimeUnit.SECONDS))
        request.answer("secret".toCharArray())
        opening.result().opened()
        assertEquals("secret", got.poll())
        assertSame(request, next.hidden.poll(5, TimeUnit.SECONDS))
        assertNull(relay.request)
        assertTrue(first.shown.isEmpty())
    }

    @Test
    fun aPassphraseAskedWhileHandingOverWaitsForTheNextScreen() {
        val relay = PassphraseRelay()
        connections.passphraseScreen = relay
        val got = LinkedBlockingQueue<String>()
        backend.onEnsure = { profile, passphrase ->
            got.put(passphrase("k")?.let { String(it) } ?: "null")
            profile.alias
        }
        val first = Passphrases()
        relay.attach(first)
        relay.handOver(first)
        val opening = run(connections.openSftp(owner, "p1"))
        waitFor { relay.request != null }
        val next = Passphrases()
        relay.attach(next)
        checkNotNull(next.shown.poll(5, TimeUnit.SECONDS)).answer("later".toCharArray())
        opening.result().opened()
        assertEquals("later", got.poll())
        assertTrue(first.shown.isEmpty())
    }

    @Test
    fun aScreenThatLeavesGivesNoPassphraseAndNoScreenAsksNothing() {
        val relay = PassphraseRelay()
        connections.passphraseScreen = relay
        val got = LinkedBlockingQueue<String>()
        backend.onEnsure = { profile, passphrase ->
            got.put(passphrase("k")?.let { String(it) } ?: "null")
            profile.alias
        }
        val screen = Passphrases()
        relay.attach(screen)
        val opening = run(connections.openSftp(owner, "p1"))
        val request = checkNotNull(screen.shown.poll(5, TimeUnit.SECONDS))
        relay.detach(screen)
        assertSame(request, screen.hidden.poll(5, TimeUnit.SECONDS))
        opening.result().opened()
        assertEquals("null", got.poll())
        assertNull(relay.request)
        // With no screen attached the key gets no passphrase, and nothing is shown.
        connections.openSftp(owner, "p1").await().opened()
        assertEquals("null", got.poll())
        assertTrue(screen.shown.isEmpty())
        // A screen that is not the attached one neither hands on nor detaches.
        relay.attach(screen)
        relay.handOver(Passphrases())
        relay.detach(Passphrases())
        val again = run(connections.openSftp(owner, "p1"))
        checkNotNull(screen.shown.poll(5, TimeUnit.SECONDS)).answer("x".toCharArray())
        again.result().opened()
        assertEquals("x", got.poll())
    }

    @Test
    fun thePassphraseWaitEndsAtTheQuestionTime() {
        val clock = FakeClock()
        val timed = SshConnections(backend, prompts, turns, clock, timer)
        timed.admit()
        timed.passphraseScreen = Passphrases()
        backend.onEnsure = { profile, passphrase ->
            passphrase("k")
            profile.alias
        }
        val opening = run(timed.openSftp(owner, "p1"))
        // Once it waits for the answer, the question's time passes on the fake clock.
        waitFor { timed.passphraseWaits >= 1 }
        clock.now.addAndGet(prompts.timeout.toNanos())
        assertEquals(StopReason.PassphraseTimedOut, opening.result().stop())
    }

    @Test
    fun theCancelHandleIsClosedOnce() {
        // Success.
        connections.openSftp(owner, "p1").await().opened()
        // A failure.
        backend.onOpen = { _, _ -> throw SftpFailure.SessionLost() }
        connections.openSftp(owner, "p1").await()
        // A cancel while waiting in line.
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockOpens(entered, release)
        val ahead = run(connections.openSftp(owner, "p1"))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val waiting = connections.openSftp(owner, "p2")
        val behind = run(waiting)
        waiting.cancel()
        behind.result()
        release.countDown()
        ahead.result()
        // An attempt refused at once.
        connections.signalsMissing(true)
        assertSame(OpenFailure.NoSignals, connections.openSftp(owner, "p1").await().failure())
        assertEquals(5, backend.tokens.size)
        assertEquals(listOf(1, 1, 1, 1, 1), backend.tokens.map { it.closes.get() })
    }

    @Test
    fun theBackgroundAndTheMissingSignalsRefuseAnOpen() {
        connections.beginCleanup()
        connections.endCleanup(nextForeground = false)
        assertEquals(StopReason.Background, connections.openSftp(owner, "p1").await().stop())
        connections.admit()
        connections.signalsMissing(true)
        assertSame(OpenFailure.NoSignals, connections.openSftp(owner, "p1").await().failure())
        assertTrue(log.isEmpty())
    }

    @Test
    fun aReopenRequestDuringCleanupIsKept() {
        connections.beginCleanup()
        val kept = connections.openSftp(owner, "p1")
        assertSame(AttemptStatus.Held, kept.status.value)
        val opening = run(kept)
        waitFor { connections.lineWaits >= 1 }
        // The cleanup ends with the foreground next: it looks again and is still kept until the
        // foreground stage.
        connections.endCleanup(nextForeground = true)
        waitFor { connections.lineWaits >= 2 }
        assertFalse(opening.isDone)
        connections.admit()
        opening.result().opened()

        // A cleanup that ends in the background ends the kept attempts.
        connections.beginCleanup()
        val dropped = run(connections.openSftp(owner, "p1"))
        connections.endCleanup(nextForeground = false)
        assertEquals(StopReason.Background, dropped.result().stop())
    }

    @Test
    fun handlesCloseInOrderOnBackground() {
        val sftp = connections.openSftp(owner, "p1").await().opened()
        val reader = (sftp.openRead("/f") as SftpResult.Ok).value
        val exec = connections.openExec(other, "p2", "git status", LIMIT).await().opened()
        log.clear()
        connections.beginCleanup()
        val owners = connections.closeAll(CloseReason.Background)
        assertEquals(setOf(owner, other), owners)
        assertEquals(
            listOf("sftp1 forceClose", "sftp1.reader close", "sftp1 close", "exec1 forceClose", "exec1 close"),
            log.toList(),
        )
        assertEquals(CloseReason.Background, sftp.closedFor)
        assertEquals(CloseReason.Background, reader.closedFor)
        assertEquals(emptyList<SshHandle>(), connections.openHandles)
        assertEquals(SftpResult.Closed(CloseReason.Background), sftp.list("/"))
        assertEquals(SftpResult.Closed(CloseReason.Background), reader.read(10u))
        assertEquals(ExecRead.Closed(CloseReason.Background), exec.next(null))
    }

    @Test
    fun oneFailingCloseDoesNotSkipTheOthers() {
        val first = connections.openSftp(owner, "p1").await().opened()
        connections.openSftp(owner, "p1").await().opened()
        backend.sftps[0].failForceClose = true
        log.clear()
        connections.closeAll(CloseReason.NetworkChanged)
        assertEquals(listOf("sftp1 forceClose", "sftp1 close", "sftp2 forceClose", "sftp2 close"), log.toList())
        assertEquals(CloseReason.NetworkChanged, first.closedFor)
    }

    @Test
    fun aClosedWrapperRefusesNewCalls() {
        val sftp = connections.openSftp(owner, "p1").await().opened()
        assertEquals(SftpResult.Ok("/home/test"), sftp.canonicalize("."))
        sftp.close()
        assertEquals(CloseReason.Owner, sftp.closedFor)
        val calls = log.size
        assertEquals(SftpResult.Closed(CloseReason.Owner), sftp.canonicalize("."))
        assertEquals(SftpResult.Closed(CloseReason.Owner), sftp.openRead("/f"))
        assertEquals(calls, log.size)
        // Closing again does nothing.
        sftp.close()
        assertEquals(calls, log.size)
    }

    @Test
    fun aReaderReturnedAfterCloseIsClosed() {
        val sftp = connections.openSftp(owner, "p1").await().opened()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        backend.sftps[0].onOpenRead = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            Reader("late")
        }
        val opening = threads.submit<SftpResult<SftpReaderHandle>> { sftp.openRead("/f") }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        connections.closeAll(CloseReason.Background)
        release.countDown()
        assertEquals(SftpResult.Closed(CloseReason.Background), opening.get(5, TimeUnit.SECONDS))
        assertTrue(log.contains("late close"))
    }

    @Test
    fun anIllegalStateAfterAppCloseIsAClosedResult() {
        val sftp = connections.openSftp(owner, "p1").await().opened()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        backend.sftps[0].onList = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            error("the native handle was freed")
        }
        val listing = threads.submit<SftpResult<List<SftpEntryRecord>>> { sftp.list("/") }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        sftp.close()
        release.countDown()
        assertEquals(SftpResult.Closed(CloseReason.Owner), listing.get(5, TimeUnit.SECONDS))

        // Without a close by the app the exception is a defect and goes on.
        val open = connections.openSftp(owner, "p1").await().opened()
        backend.sftps[1].onList = { error("not closed by the app") }
        assertThrows(IllegalStateException::class.java) { open.list("/") }
        // A library failure is a failure.
        backend.sftps[1].onList = { throw SftpFailure.PermissionDenied() }
        assertTrue((open.list("/") as SftpResult.Failed).failure is SftpFailure.PermissionDenied)
    }

    @Test
    fun appStopReasonAndExitAreKeptApart() {
        val exec = connections.openExec(owner, "p1", "git log", LIMIT).await().opened()
        val port = backend.execs.single()
        port.events.put(ExecEventRecord.Stdout(byteArrayOf(1)))
        port.events.put(ExecEventRecord.Exit(ExitRecord.Code(0u)))
        assertTrue((exec.next(null) as ExecRead.Event).event is ExecEventRecord.Stdout)
        // The app stops it at its display limit, after the command ended on its own.
        exec.stop(AppStopReason.DisplayLimit)
        exec.stop(AppStopReason.UserCancel)
        assertEquals(listOf("exec1 forceClose", "exec1 forceClose"), log.takeLast(2))
        assertTrue((exec.next(null) as ExecRead.Event).event is ExecEventRecord.Exit)
        assertEquals(AppStopReason.DisplayLimit, exec.appStop)
        assertEquals(ExecEnd.Exit(ExitRecord.Code(0u)), exec.end)
        // Reading the end freed it, with no force close of its own; the owner's close does nothing more.
        assertEquals("exec1 close", log.last())
        exec.close()
        assertEquals(listOf("exec1 forceClose", "exec1 forceClose", "exec1 close"), log.takeLast(3))
    }

    @Test
    fun aChangeMarksTheIdUntilTheResult() {
        val store = Store(ProfileSave.PublishedSyncFailed(IllegalStateException("sync")))
        val during = LinkedBlockingQueue<Pair<Boolean, OpenResult<*>>>()
        store.during = { during.put(connections.isChanging("p1") to connections.openSftp(owner, "p1").await()) }
        val save = connections.updateProfile(store, backend.profiles.getValue("p1"))
        assertTrue(save is ProfileSave.PublishedSyncFailed)
        val (marked, refused) = during.single()
        assertTrue(marked)
        assertEquals(StopReason.ProfileChanged, refused.stop())
        assertFalse(connections.isChanging("p1"))
        // Another profile was not marked, and after the change the profile opens again.
        connections.openSftp(owner, "p1").await().opened()
    }

    @Test
    fun aNewOpenDuringARenameIsRefused() {
        val store = Store(ProfileSave.Published)
        val refused = LinkedBlockingQueue<OpenResult<*>>()
        store.during = {
            refused.put(connections.openExec(owner, "p1", "git status", LIMIT).await())
            refused.put(connections.openExec(owner, "p2", "git status", LIMIT).await())
        }
        connections.renameProfile(store, "p1", "box-2")
        assertEquals(StopReason.ProfileChanged, refused.take().stop())
        refused.take().opened()
    }

    @Test
    fun inspectWithoutTargetWhenEnsureFails() {
        val reads = CopyOnWriteArrayList<String?>()
        val diagnosis = SshDiagnosis(connections) { alias, _ -> "read ${alias ?: "none"}".also { reads += alias } }
        val held = diagnosis.run(owner, "p1", SshPurposeInput.Sftp)
        assertTrue(held is SshDiagnosis.Result.ForTarget)
        assertEquals("read box", (held as SshDiagnosis.Result.ForTarget).record)
        // A failed registration still gives the reading without a target, with the failure.
        backend.onEnsure = { _, _ -> throw SshTargetException(SshTargetException.Kind.KeyMissing, "k") }
        val failed = diagnosis.run(owner, "p1", SshPurposeInput.Sftp)
        assertTrue(failed.toString(), failed is SshDiagnosis.Result.WithoutTarget)
        failed as SshDiagnosis.Result.WithoutTarget
        assertEquals("read none", failed.record)
        assertTrue(failed.failure is OpenFailure.Target)
        assertEquals(listOf("box", null), reads.toList())
    }

    @Test
    fun aLateInspectIsDropped() {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        var changeWhileReading = false
        val diagnosis =
            SshDiagnosis(connections) { alias, _ ->
                if (changeWhileReading) backend.reregister("p1")
                if (alias == "box" && reading.count > 0) {
                    reading.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                "read $alias"
            }
        val first = threads.submit<SshDiagnosis.Result<String>?> { diagnosis.run(owner, "p1", SshPurposeInput.Sftp) }
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        // A later run comes back first; the earlier one's result is dropped when it comes.
        assertTrue(diagnosis.run(owner, "p2", SshPurposeInput.Sftp) is SshDiagnosis.Result.ForTarget)
        release.countDown()
        assertNull(first.get(5, TimeUnit.SECONDS))
        // A registration that changed before the reading came back drops it too.
        changeWhileReading = true
        assertNull(diagnosis.run(owner, "p1", SshPurposeInput.Sftp))
    }

    @Test
    fun aKeyDeleteDropsTheReferencesFirstWithTheUsersMarked() {
        val store = Store(ProfileSave.Published)
        store.users = listOf("p1")
        val keys = Keys()
        val during = LinkedBlockingQueue<List<Boolean>>()
        store.during = {
            during.put(
                listOf(
                    connections.isChanging("p1"),
                    connections.isChanging("p2"),
                    KeyNames.keyNameBusy("k"),
                    keys.calls.isEmpty(),
                ),
            )
        }
        val deletion = connections.deleteKey(store, keys, "k")
        val expected = KeyDeletion.Deleted(ProfileSave.Published, KeyVault.Removal.Removed, FileChange.Published)
        assertEquals(expected, deletion)
        assertEquals(listOf(true, false, true, true), during.single())
        assertEquals(listOf("key k", "public k"), keys.calls.toList())
        assertFalse(connections.isChanging("p1"))
        assertFalse(KeyNames.keyNameBusy("k"))
    }

    @Test
    fun aFailedReferenceSaveIsNotKeyMissing() {
        val keys = Keys()
        val failure = IllegalStateException("disk")
        val deletion = connections.deleteKey(Store(ProfileSave.NotPublished(failure)), keys, "k")
        // Nothing changed: the key and its file were not touched, and the name is free again.
        assertEquals(KeyDeletion.NothingChanged(failure), deletion)
        assertTrue(keys.calls.isEmpty())
        assertFalse(KeyNames.keyNameBusy("k"))
    }

    @Test
    fun aRetryReadsTheActualState() {
        val store = Store(ProfileSave.Published)
        store.users = listOf("p1")
        val keys = Keys()
        keys.failing = "public"
        val first = connections.deleteKey(store, keys, "k")
        assertTrue(first is KeyDeletion.Unfinished)
        first as KeyDeletion.Unfinished
        assertEquals(KeyVault.Removal.Removed, first.key)
        // The retry finds no reference and no key left, and does only the public key file.
        val retryStore = Store(ProfileSave.Unchanged)
        keys.key = KeyVault.Removal.Unchanged
        val retry = connections.deleteKey(retryStore, keys, "k")
        val onlyTheFile = KeyDeletion.Deleted(ProfileSave.Unchanged, KeyVault.Removal.Unchanged, FileChange.Published)
        assertEquals(onlyTheFile, retry)
        // A key step that throws leaves the public key file for the retry.
        keys.failing = "key"
        keys.calls.clear()
        val keyFailed = connections.deleteKey(retryStore, keys, "k")
        assertTrue(keyFailed is KeyDeletion.Unfinished && keyFailed.key == null)
        assertEquals(listOf("key k"), keys.calls.toList())
    }

    @Test
    fun aCreateOfADeletingNameIsRefused() {
        val store = Store(ProfileSave.Published)
        val refused = LinkedBlockingQueue<Any>()
        store.during = {
            refused.put(runCatching { KeyNames.whileNotDeleting("k") { "made" } }.exceptionOrNull() ?: "made")
            refused.put(connections.deleteKey(Store(ProfileSave.Published), Keys(), "k"))
        }
        connections.deleteKey(store, Keys(), "k")
        assertTrue(refused.take() is KeyNameBusyException)
        assertSame(KeyDeletion.Busy, refused.take())
        // Once the delete ended, the name is free.
        assertEquals("made", KeyNames.whileNotDeleting("k") { "made" })
    }

    @Test
    fun aRemoveFailingBeforePublishUnmarks() {
        val sftp = connections.openSftp(owner, "p1").await().opened()
        notices.clear()
        val removal = connections.removeProfile(Store(ProfileSave.NotPublished(IllegalStateException("disk"))), "p1")
        assertTrue(removal.save is ProfileSave.NotPublished)
        assertNull(removal.forgetFailure)
        assertTrue(log.none { it.startsWith("forget") })
        assertFalse(connections.isChanging("p1"))
        // The handles closed before the save, whatever its result.
        assertEquals(CloseReason.ProfileRemoved, sftp.closedFor)
        assertEquals(listOf<SshNotice>(SshNotice.Closed(CloseReason.ProfileRemoved)), notices.toList())
    }

    @Test
    fun aRemoveOfAMissingIdStillForgets() {
        connections.openSftp(owner, "p1").await().opened()
        val removal = connections.removeProfile(Store(ProfileSave.Unchanged), "p1")
        assertSame(ProfileSave.Unchanged, removal.save)
        assertEquals("forget p1", log.last())
        assertNull(backend.currentStamp("p1"))
        // A failure to forget is returned; the rest went on.
        backend.forgetFailure = IllegalStateException("library closed")
        val failed = connections.removeProfile(Store(ProfileSave.Published), "p2")
        assertEquals("library closed", failed.forgetFailure?.message)
        assertFalse(connections.isChanging("p2"))
    }

    @Test
    fun releasingAnOwnerStopsItsAttemptsAndClosesItsHandles() {
        val mine = connections.openSftp(owner, "p1").await().opened()
        val theirs = connections.openSftp(other, "p1").await().opened()
        val entered = CountDownLatch(1)
        backend.onOpen = { _, token ->
            entered.countDown()
            while (token.cancels.get() == 0) Thread.sleep(5)
            throw SftpFailure.Cancelled()
        }
        val opening = run(connections.openSftp(owner, "p2"))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        connections.release(owner)
        assertEquals(StopReason.OwnerGone, opening.result().stop())
        assertEquals(CloseReason.Owner, mine.closedFor)
        assertNull(theirs.closedFor)
        notices.clear()
        connections.notifyOwners(SshNotice.NetworkMissing)
        assertTrue(notices.isEmpty())
    }

    @Test
    fun theTurnEndEndsTheLocalNetworkWaitsOncePerTurn() {
        connections.openSftp(owner, "p1").await()
        backend.onOpen = { _, _ -> throw SftpFailure.SessionLost() }
        connections.openSftp(owner, "p1").await()
        // A refused attempt never held the turn.
        connections.signalsMissing(true)
        connections.openSftp(owner, "p1").await()
        assertEquals(2, turnBegins.get())
        assertEquals(2, turnEnds.get())
    }

    @Test
    fun theTurnEndsBeforeTheNextAttemptTakesIt() {
        backend.onPrepare = { order += "prepare" }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockOpens(entered, release)
        val first = run(connections.openSftp(owner, "p1"))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val second = run(connections.openSftp(other, "p2"))
        // The second attempt waits in line while the first holds the turn.
        waitFor { connections.lineWaits >= 1 }
        backend.onOpen = { _, _ -> }
        release.countDown()
        first.result().opened()
        second.result().opened()
        assertEquals(listOf("begin", "prepare", "end", "begin", "prepare", "end"), order.toList())
        // Each turn call is made in the lock the next attempt takes the turn in.
        assertEquals(listOf(true, true, true, true), turnCallsInLock.toList())
    }

    @Test
    fun aCancelBeforeAwaitFreesTheLine() {
        val never = connections.openSftp(owner, "p1")
        never.cancel()
        assertEquals(1, backend.tokens[0].closes.get())
        assertEquals(0, connections.attemptCount)
        run(connections.openSftp(owner, "p2")).result().opened()
        // An await after the cancel returns the stop and runs nothing.
        assertEquals(StopReason.UserCancel, never.await().stop())
        // The owner going away before the await frees the line too.
        val gone = connections.openSftp(other, "p1")
        connections.release(other)
        run(connections.openSftp(owner, "p1")).result().opened()
        assertEquals(StopReason.OwnerGone, gone.await().stop())
        assertEquals(listOf(1, 1, 1, 1), backend.tokens.map { it.closes.get() })
        assertEquals(2, log.count { it == "prepare" })
    }

    @Test
    fun aQueuedCancelKeepsTheStatusOfTheTurnHolder() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockOpens(entered, release)
        val first = connections.openSftp(owner, "p1")
        val opening = run(first)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val second = connections.openSftp(other, "p2")
        val behindResult = LinkedBlockingQueue<OpenResult<SftpHandle>>()
        val awaiting = CountDownLatch(1)
        Thread {
            awaiting.countDown()
            behindResult.put(second.await())
        }.start()
        // Its thread runs the await and waits there, not only its status from the admission.
        assertTrue(awaiting.await(5, TimeUnit.SECONDS))
        waitFor { connections.lineWaits >= 1 }
        assertEquals(AttemptStatus.Waiting(first.info), second.status.value)
        second.cancel()
        assertEquals(StopReason.UserCancel, checkNotNull(behindResult.poll(5, TimeUnit.SECONDS)).stop())
        assertSame(AttemptStatus.Running, first.status.value)
        backend.onOpen = { _, _ -> }
        release.countDown()
        opening.result().opened()
    }

    @Test
    fun cancelAheadCancelsOnlyTheAttemptItShowed() {
        val finished = connections.openSftp(owner, "p1")
        finished.await().opened()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockOpens(entered, release)
        val held = connections.openSftp(owner, "p1")
        val running = run(held)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val behind = connections.openSftp(other, "p2")
        val token = backend.tokens[1]
        // The screen behind still shows the attempt that ended: the one running now stays.
        behind.cancelAhead(finished.info)
        // An attempt that ended cancels nothing.
        finished.cancelAhead(held.info)
        assertEquals(0, token.cancels.get())
        behind.cancelAhead(held.info)
        assertEquals(1, token.cancels.get())
        release.countDown()
        assertEquals(StopReason.UserCancel, running.result().stop())
        backend.onOpen = { _, _ -> }
        run(behind).result().opened()
    }

    @Test
    fun aCancelAfterTheHandOverLeavesTheCommandAlone() {
        val attempt = connections.openExec(owner, "p1", "git log", LIMIT)
        connections.onHandOver = { attempt.cancel() }
        val exec = attempt.await().opened()
        val token = backend.tokens.single()
        assertEquals(0, token.cancels.get())
        assertNull(exec.closedFor)
    }

    @Test
    fun aReaderClosedByItsOwnerDuringTheSessionCloseIsClosedOnce() {
        val sftp = connections.openSftp(owner, "p1").await().opened()
        val reader = (sftp.openRead("/f") as SftpResult.Ok).value
        val inForceClose = CountDownLatch(1)
        val go = CountDownLatch(1)
        backend.sftps[0].onForceClose = {
            inForceClose.countDown()
            check(go.await(5, TimeUnit.SECONDS))
        }
        val closing = threads.submit { sftp.close() }
        assertTrue(inForceClose.await(5, TimeUnit.SECONDS))
        // The owner closes the reader while the session's close runs.
        reader.close()
        go.countDown()
        closing.get(5, TimeUnit.SECONDS)
        assertEquals(1, log.count { it == "sftp1.reader close" })
        assertEquals(0, log.count { it == "sftp1.reader forceClose" })
        assertTrue(log.indexOf("sftp1.reader close") < log.indexOf("sftp1 close"))
    }

    @Test
    fun aSessionCloseWaitsForAReaderItsOwnerStartedClosing() {
        val sftp = connections.openSftp(owner, "p1").await().opened()
        val reader = (sftp.openRead("/f") as SftpResult.Ok).value
        val inForceClose = CountDownLatch(1)
        val go = CountDownLatch(1)
        val readerPort = backend.sftps[0].readers.single()
        readerPort.onForceClose = {
            inForceClose.countDown()
            check(go.await(5, TimeUnit.SECONDS))
        }
        // The owner closes the reader first; its force close waits for a read under way.
        val readerClose = threads.submit { reader.close() }
        assertTrue(inForceClose.await(5, TimeUnit.SECONDS))
        val sessionClose = Thread { sftp.close() }.apply { start() }
        // The session's close waits for that reader's release.
        waitFor { reader.releaseAwaits >= 1 }
        go.countDown()
        readerClose.get(5, TimeUnit.SECONDS)
        sessionClose.join(5000)
        assertEquals(1, log.count { it == "sftp1.reader close" })
        assertTrue(log.indexOf("sftp1.reader close") < log.indexOf("sftp1 close"))
    }

    @Test
    fun closeAllWaitsForACloseAnOwnerStarted() {
        val sftp = connections.openSftp(owner, "p1").await().opened()
        val inForceClose = CountDownLatch(1)
        val go = CountDownLatch(1)
        backend.sftps[0].onForceClose = {
            inForceClose.countDown()
            check(go.await(5, TimeUnit.SECONDS))
        }
        val closing = threads.submit { sftp.close() }
        assertTrue(inForceClose.await(5, TimeUnit.SECONDS))
        val all = LinkedBlockingQueue<Set<SshOwner>>()
        Thread { all.put(connections.closeAll(CloseReason.Background)) }.start()
        // closeAll reached the wait for the owner's close.
        waitFor { sftp.releaseAwaits >= 1 }
        assertTrue(all.isEmpty())
        go.countDown()
        // The owner closed it: closeAll waited for that close and names no owner of its own.
        assertEquals(emptySet<SshOwner>(), all.poll(5, TimeUnit.SECONDS))
        assertTrue(log.contains("sftp1 close"))
        closing.get(5, TimeUnit.SECONDS)
        assertEquals(1, log.count { it == "sftp1 close" })
        assertEquals(emptyList<SshHandle>(), connections.openHandles)
    }

    @Test
    fun aClosingWrapperTakesNoCallWhileItsCloseRuns() {
        val sftp = connections.openSftp(owner, "p1").await().opened()
        val reader = (sftp.openRead("/f") as SftpResult.Ok).value
        val exec = connections.openExec(owner, "p2", "git log", LIMIT).await().opened()
        val sftpPort = backend.sftps[0]
        val readerPort = sftpPort.readers.single()
        val execPort = backend.execs[0]
        val inForceClose = CountDownLatch(1)
        val go = CountDownLatch(1)
        sftpPort.onForceClose = {
            inForceClose.countDown()
            check(go.await(5, TimeUnit.SECONDS))
        }
        val closing = threads.submit<Set<SshOwner>> { connections.closeAll(CloseReason.NetworkChanged) }
        assertTrue(inForceClose.await(5, TimeUnit.SECONDS))
        val sftpCalls = sftpPort.calls.get()
        val execCalls = execPort.calls.get()
        assertEquals(SftpResult.Closed(CloseReason.NetworkChanged), sftp.canonicalize("."))
        assertEquals(SftpResult.Closed(CloseReason.NetworkChanged), sftp.openRead("/g"))
        assertEquals(SftpResult.Closed(CloseReason.NetworkChanged), reader.read(1u))
        assertEquals(ExecRead.Closed(CloseReason.NetworkChanged), exec.next(null))
        assertEquals(sftpCalls, sftpPort.calls.get())
        assertEquals(execCalls, execPort.calls.get())
        assertEquals(0, readerPort.calls.get())
        go.countDown()
        assertEquals(setOf(owner), closing.get(5, TimeUnit.SECONDS))
    }

    @Test
    fun anOpenBetweenTheCleanupAndTheForegroundIsKept() {
        connections.beginCleanup()
        connections.endCleanup(nextForeground = true)
        val kept = connections.openSftp(owner, "p1")
        assertSame(AttemptStatus.Held, kept.status.value)
        val opening = run(kept)
        // Its thread waits in line, kept.
        waitFor { connections.lineWaits >= 1 }
        assertFalse(opening.isDone)
        connections.admit()
        opening.result().opened()
    }

    @Test
    fun theCleanupStartRefusesCallsAndHandOvers() {
        val sftp = connections.openSftp(owner, "p1").await().opened()
        val port = backend.sftps[0]
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockOpens(entered, release)
        val opening = run(connections.openSftp(owner, "p2"))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        connections.beginCleanup()
        val calls = port.calls.get()
        assertEquals(SftpResult.Closed(CloseReason.Background), sftp.canonicalize("."))
        assertEquals(calls, port.calls.get())
        // The attempt that was opening is not handed over.
        release.countDown()
        assertEquals(StopReason.Background, opening.result().stop())
        assertEquals(listOf(sftp), connections.openHandles)
        assertEquals(setOf(owner), connections.closeAll(CloseReason.Background))
        assertEquals(emptyList<SshHandle>(), connections.openHandles)
    }

    @Test
    fun aChangeStartedBeforeTheCleanupRefusesTheKeptOpen() {
        val saving = CountDownLatch(1)
        val saved = CountDownLatch(1)
        val store = Store(ProfileSave.Published)
        store.during = {
            saving.countDown()
            check(saved.await(5, TimeUnit.SECONDS))
        }
        val change = threads.submit<ProfileSave> { connections.renameProfile(store, "p1", "box-2") }
        assertTrue(saving.await(5, TimeUnit.SECONDS))
        connections.beginCleanup()
        val prepare = connections.prepareTarget(owner, "p1")
        connections.endCleanup(nextForeground = true)
        connections.admit()
        assertEquals(StopReason.ProfileChanged, run(prepare).result().stop())
        saved.countDown()
        change.get(5, TimeUnit.SECONDS)
        assertTrue(log.none { it.startsWith("ensure") })
    }

    @Test
    fun aKeptOpenOfAProfileChangedMeanwhileIsRefusedAtTheForeground() {
        connections.beginCleanup()
        val kept = connections.prepareTarget(owner, "p1")
        val saving = CountDownLatch(1)
        val saved = CountDownLatch(1)
        val store = Store(ProfileSave.Published)
        store.during = {
            saving.countDown()
            check(saved.await(5, TimeUnit.SECONDS))
        }
        val change = threads.submit<ProfileSave> { connections.renameProfile(store, "p1", "box-2") }
        assertTrue(saving.await(5, TimeUnit.SECONDS))
        connections.endCleanup(nextForeground = true)
        connections.admit()
        assertEquals(StopReason.ProfileChanged, kept.await().stop())
        saved.countDown()
        change.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun aFailureAfterTheRegistrationChangedIsNotShown() {
        val auth = SshFailure.AuthFailed("me", "box", listOf("publickey"), emptyList())
        backend.onOpen = { _, _ ->
            backend.reregister("p1")
            throw SftpFailure.Ssh(auth)
        }
        assertEquals(StopReason.RegistrationChanged, connections.openSftp(owner, "p1").await().stop())
    }

    @Test
    fun aFailureKeepsTheRegistrationItUsed() {
        backend.onOpen = { _, _ -> throw SftpFailure.Ssh(SshFailure.UserRequired("box")) }
        val attempt = connections.openSftp(owner, "p1")
        val failed = attempt.await() as OpenResult.Failed
        val registered = checkNotNull(failed.registered)
        assertEquals("box", registered.alias)
        assertTrue(connections.isCurrent(attempt.info.profileId, registered))
        backend.reregister("p1")
        assertFalse(connections.isCurrent("p1", registered))
        // A failure before the registration has none.
        assertNull((connections.openSftp(owner, "none").await() as OpenResult.Failed).registered)
    }

    @Test
    fun aCancelWinsOverAnAnswerThatCameFirst() {
        lateinit var attempt: SshConnections.Attempt<SftpHandle>
        val given = "secret".toCharArray()
        connections.passphraseScreen =
            object : PassphraseScreen {
                override fun show(request: PassphraseRequest) {
                    attempt.cancel()
                    request.answer(given)
                }

                override fun hide(request: PassphraseRequest) = Unit
            }
        val thrown = LinkedBlockingQueue<Throwable>()
        backend.onEnsure = { profile, passphrase ->
            try {
                passphrase("k")
            } catch (e: Throwable) {
                thrown.put(e)
                throw e
            }
            profile.alias
        }
        attempt = connections.openSftp(owner, "p1")
        assertEquals(StopReason.UserCancel, run(attempt).result().stop())
        assertTrue(thrown.poll(5, TimeUnit.SECONDS) is java.util.concurrent.CancellationException)
        assertTrue(given.all { it == '\u0000' })
    }

    @Test
    fun theDeadlineWinsOverAnAnswerThatCameFirst() {
        val clock = FakeClock()
        val timed = SshConnections(backend, prompts, turns, clock, timer)
        timed.admit()
        val given = "secret".toCharArray()
        timed.passphraseScreen =
            object : PassphraseScreen {
                override fun show(request: PassphraseRequest) {
                    clock.now.addAndGet(prompts.timeout.toNanos() + 1)
                    request.answer(given)
                }

                override fun hide(request: PassphraseRequest) = Unit
            }
        backend.onEnsure = { profile, passphrase ->
            passphrase("k")
            profile.alias
        }
        assertEquals(StopReason.PassphraseTimedOut, timed.openSftp(owner, "p1").await().stop())
        assertTrue(given.all { it == '\u0000' })
    }

    @Test
    fun aScreenThatThrowsInShowGetsItsRequestEnded() {
        val given = "secret".toCharArray()
        val hidden = LinkedBlockingQueue<PassphraseRequest>()
        connections.passphraseScreen =
            object : PassphraseScreen {
                override fun show(request: PassphraseRequest) {
                    request.answer(given)
                    error("no window for the test")
                }

                override fun hide(request: PassphraseRequest) = hidden.put(request)
            }
        val got = LinkedBlockingQueue<String>()
        backend.onEnsure = { profile, passphrase ->
            got.put(passphrase("k")?.let { String(it) } ?: "null")
            profile.alias
        }
        connections.openSftp(owner, "p1").await().opened()
        assertEquals("null", got.poll())
        assertTrue(given.all { it == '\u0000' })
        assertNotNull(hidden.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun outputThatComesAfterTheAppClosedTheCommandIsDropped() {
        val exec = connections.openExec(owner, "p1", "git log", LIMIT).await().opened()
        val port = backend.execs.single()
        val inNext = CountDownLatch(1)
        val go = CountDownLatch(1)
        port.onNext = {
            inNext.countDown()
            check(go.await(5, TimeUnit.SECONDS))
            ExecEventRecord.Exit(ExitRecord.Code(0u))
        }
        val reading = threads.submit<ExecRead> { exec.next(null) }
        assertTrue(inNext.await(5, TimeUnit.SECONDS))
        exec.close()
        go.countDown()
        assertEquals(ExecRead.Closed(CloseReason.Owner), reading.get(5, TimeUnit.SECONDS))
        assertNull(exec.end)
    }

    @Test
    fun aStopFailureOfAnOpenCommandIsNotSwallowed() {
        val exec = connections.openExec(owner, "p1", "git log", LIMIT).await().opened()
        backend.execs.single().failForceClose = true
        assertThrows(IllegalStateException::class.java) { exec.stop(AppStopReason.UserCancel) }
    }

    @Test
    fun aCommandIsStoppedAtItsLimit() {
        val exec = connections.openExec(owner, "p1", "git log", Duration.ofSeconds(30)).await().opened()
        val task = timer.tasks.single()
        // Started when the library's open returned, with the whole limit; no clock is read for it.
        assertEquals(Duration.ofSeconds(30), task.delay)
        task.run()
        assertEquals(AppStopReason.AppTimeout, exec.appStop)
        assertEquals("exec1 forceClose", log.last())
        exec.close()
        assertTrue(task.cancelled)
    }

    @Test
    fun aCommandIsFreedAfterItsEnd() {
        val exec = connections.openExec(owner, "p1", "git log", LIMIT).await().opened()
        val port = backend.execs.single()
        port.events.put(ExecEventRecord.Exit(ExitRecord.Code(0u)))
        assertTrue((exec.next(null) as ExecRead.Event).event is ExecEventRecord.Exit)
        assertEquals(listOf("exec1 close"), log.filter { it.startsWith("exec1") })
        assertEquals(emptyList<SshHandle>(), connections.openHandles)
        val limit = timer.tasks.single()
        assertTrue(limit.cancelled)
        // The end is given again without the library.
        val calls = port.calls.get()
        assertTrue((exec.next(null) as ExecRead.Event).event is ExecEventRecord.Exit)
        assertEquals(calls, port.calls.get())
        assertEquals(ExecEnd.Exit(ExitRecord.Code(0u)), exec.end)
        // A limit that passes later and a close by the owner do nothing.
        limit.run()
        exec.close()
        assertEquals(1, log.count { it.startsWith("exec1") })
        assertNull(exec.appStop)

        // A failure ends it the same way.
        val failing = connections.openExec(owner, "p1", "git log", LIMIT).await().opened()
        backend.execs[1].onNext = { throw ExecFailure.Cancelled() }
        assertTrue((failing.next(null) as ExecRead.Failed).failure is ExecFailure.Cancelled)
        assertEquals(listOf("exec2 close"), log.filter { it.startsWith("exec2") })
        assertTrue((failing.next(null) as ExecRead.Failed).failure is ExecFailure.Cancelled)
    }

    @Test
    fun cancelAllReturnsTheOwnersOfTheStoppedAttempts() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockOpens(entered, release)
        val opening = run(connections.openSftp(owner, "p1"))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val waiting = connections.openSftp(other, "p2")
        assertEquals(setOf(owner, other), connections.cancelAll(StopReason.NetworkChanged))
        release.countDown()
        assertEquals(StopReason.NetworkChanged, opening.result().stop())
        assertEquals(StopReason.NetworkChanged, waiting.await().stop())
        // Nothing left to stop.
        assertEquals(emptySet<SshOwner>(), connections.cancelAll(StopReason.Background))
    }

    @Test
    fun aReleasedOwnerHearsNoLaterNotice() {
        val heard = CopyOnWriteArrayList<SshNotice>()
        val screen = SshOwner { heard += it }
        connections.openSftp(screen, "p1").await().opened()
        connections.openSftp(owner, "p1").await().opened()
        connections.release(screen)
        connections.notifyEach(setOf(screen, owner), SshNotice.Closed(CloseReason.Background))
        assertTrue(heard.isEmpty())
        assertEquals(listOf<SshNotice>(SshNotice.Closed(CloseReason.Background)), notices.toList())
    }

    @Test
    fun aCancelWithdrawsTheQuestionsBeforeTheOpenReturns() {
        val screen = Screen()
        prompts.attach(screen)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val answered = LinkedBlockingQueue<String>()
        backend.onOpen = { _, _ ->
            threads.submit { answered.put(prompts.password("me", "box") ?: "none") }
            entered.countDown()
            // This open does not end on the cancel of its handle.
            check(release.await(5, TimeUnit.SECONDS))
        }
        val attempt = connections.openSftp(owner, "p1")
        val opening = run(attempt)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        checkNotNull(screen.shown.poll(5, TimeUnit.SECONDS))
        attempt.cancel()
        // The question went back while the open still runs.
        assertEquals("none", answered.poll(5, TimeUnit.SECONDS))
        assertNull(prompts.shownQuestion)
        assertFalse(opening.isDone)
        release.countDown()
        assertEquals(StopReason.UserCancel, opening.result().stop())
    }

    @Test
    fun aRemoveWithAFailedSyncStillForgets() {
        connections.openSftp(owner, "p1").await().opened()
        val removal =
            connections.removeProfile(Store(ProfileSave.PublishedSyncFailed(IllegalStateException("sync"))), "p1")
        assertEquals("sync", (removal.save as ProfileSave.PublishedSyncFailed).failure.message)
        assertNull(removal.forgetFailure)
        assertEquals("forget p1", log.last())
        assertNull(backend.currentStamp("p1"))
        assertFalse(connections.isChanging("p1"))
    }

    private companion object {
        /** The limit of the commands in these tests; only the fake timer sees it. */
        val LIMIT: Duration = Duration.ofMinutes(1)
    }

    @Test
    fun aFailureAfterTheCleanupBeganIsTheBackground() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        backend.onOpen = { _, _ ->
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            throw SftpFailure.SubsystemUnavailable()
        }
        val opening = run(connections.openSftp(owner, "p1"))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        // The cleanup began; its cancel has not come yet when the library's open fails.
        connections.beginCleanup()
        release.countDown()
        assertEquals(StopReason.Background, opening.result().stop())
    }

    @Test
    fun anAttemptThatMeetsTheCleanupBeforeItsProfileStopsThere() {
        backend.profileFailure = SshProfileException.Io("for the test")
        backend.onPrepare = { connections.beginCleanup() }
        assertEquals(StopReason.Background, connections.openSftp(owner, "p1").await().stop())
        assertTrue(log.none { it.startsWith("profile") })
    }

    @Test
    fun aWaitingAttemptThatGetsTheTurnDuringTheCleanupDoesNotStart() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockOpens(entered, release)
        val first = run(connections.openSftp(owner, "p1"))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val second = connections.openSftp(other, "p2")
        val secondResult = LinkedBlockingQueue<OpenResult<SftpHandle>>()
        val awaiting = CountDownLatch(1)
        Thread {
            awaiting.countDown()
            secondResult.put(second.await())
        }.start()
        assertTrue(awaiting.await(5, TimeUnit.SECONDS))
        waitFor { connections.lineWaits >= 1 }
        connections.beginCleanup()
        release.countDown()
        assertEquals(StopReason.Background, first.result().stop())
        assertEquals(StopReason.Background, checkNotNull(secondResult.poll(5, TimeUnit.SECONDS)).stop())
        assertEquals(1, log.count { it == "prepare" })
    }

    @Test
    fun aPassphraseWaitEndsWhenTheCleanupBegins() {
        val screen = Passphrases()
        connections.passphraseScreen = screen
        backend.onEnsure = { profile, passphrase ->
            passphrase("k")
            profile.alias
        }
        val opening = run(connections.openSftp(owner, "p1"))
        assertNotNull(screen.shown.poll(5, TimeUnit.SECONDS))
        // The cleanup begins once the attempt waits for the answer, not before it looked.
        waitFor { connections.passphraseWaits >= 1 }
        connections.beginCleanup()
        assertEquals(StopReason.Background, opening.result().stop())
        assertNotNull(screen.hidden.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun theCleanupStartNamesTheOwnersThatLaterStepsMiss() {
        val handleOwner = SshOwner { }
        val sftp = connections.openSftp(handleOwner, "p2").await().opened()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockOpens(entered, release)
        val opening = run(connections.openSftp(owner, "p1"))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val concerned = connections.beginCleanup()
        // The attempt ends on its own, and the owner closes its marked handle, before the cleanup goes on.
        release.countDown()
        assertEquals(StopReason.Background, opening.result().stop())
        sftp.close()
        val stopped = connections.cancelAll(StopReason.Background)
        val closed = connections.closeAll(CloseReason.Background)
        assertEquals(emptySet<SshOwner>(), stopped + closed)
        assertEquals(setOf(owner, handleOwner), concerned)
    }

    @Test
    fun anOwnerReleasedByAnEarlierNoticeHearsNothing() {
        val heard = CopyOnWriteArrayList<SshNotice>()
        val second = SshOwner { heard += it }
        val first = SshOwner { connections.release(second) }
        connections.openSftp(first, "p1").await().opened()
        connections.openSftp(second, "p2").await().opened()
        connections.notifyOwners(SshNotice.NetworkMissing)
        assertEquals(emptyList<SshNotice>(), heard)
    }

    @Test
    fun aReleaseWaitsForTheNoticeBeingTold() {
        val inNotice = CountDownLatch(1)
        val go = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val slow =
            SshOwner {
                inNotice.countDown()
                check(go.await(5, TimeUnit.SECONDS))
                events += "notice returned"
            }
        connections.openSftp(slow, "p1").await().opened()
        val telling = threads.submit { connections.notifyOwners(SshNotice.NetworkMissing) }
        assertTrue(inNotice.await(5, TimeUnit.SECONDS))
        val releasing =
            Thread {
                connections.release(slow)
                events += "release returned"
            }.apply { start() }
        waitFor { connections.releaseWaits >= 1 }
        go.countDown()
        telling.get(5, TimeUnit.SECONDS)
        releasing.join(5000)
        assertEquals(listOf("notice returned", "release returned"), events)
    }

    /** An owner equal to any other of the same name. */
    private data class Named(
        val name: String,
    ) : SshOwner {
        val heard = CopyOnWriteArrayList<SshNotice>()

        /** Runs after the notice was recorded. */
        @Volatile var then: (SshNotice) -> Unit = {}

        override fun onNotice(notice: SshNotice) {
            heard += notice
            then(notice)
        }
    }

    @Test
    fun twoEqualOwnersAreStillTwo() {
        val first = Named("screen")
        val second = Named("screen")
        connections.openSftp(first, "p1").await().opened()
        connections.openSftp(second, "p2").await().opened()
        assertEquals(2, connections.closeAll(CloseReason.Background).size)
        // Releasing one keeps the other's notices.
        connections.release(first)
        connections.notifyOwners(SshNotice.NetworkMissing)
        assertEquals(listOf<SshNotice>(SshNotice.NetworkMissing), second.heard)
        assertEquals(emptyList<SshNotice>(), first.heard)
    }

    @Test
    fun aReleasedOwnerStaysGoneAfterItsReleaseAndANewEqualOneIsNot() {
        val first = Named("screen")
        connections.openSftp(first, "p1").await().opened()
        connections.release(first)
        val tokens = backend.tokens.size
        val opens = log.count { it.startsWith("openSftp") || it.startsWith("openExec") }
        // After the release returned, on another thread and for another profile: no attempt starts.
        val later = threads.submit<OpenResult<SftpHandle>> { connections.openSftp(first, "p2").await() }
        assertEquals(StopReason.OwnerGone, later.result().stop())
        assertEquals(StopReason.OwnerGone, connections.openExec(first, "p1", "git log", LIMIT).await().stop())
        assertEquals(StopReason.OwnerGone, connections.prepareTarget(first, "p1").await().stop())
        assertEquals(opens, log.count { it.startsWith("openSftp") || it.startsWith("openExec") })
        assertTrue(backend.tokens.drop(tokens).all { it.closes.get() == 1 && it.cancels.get() == 0 })
        connections.notifyOwners(SshNotice.NetworkMissing)
        assertEquals(emptyList<SshNotice>(), first.heard)
        // A new screen equal to it by value is another owner: it opens and hears.
        val second = Named("screen")
        connections.openSftp(second, "p1").await().opened()
        connections.notifyOwners(SshNotice.NetworkMissing)
        assertEquals(listOf<SshNotice>(SshNotice.NetworkMissing), second.heard)
        assertEquals(emptyList<SshNotice>(), first.heard)
    }

    @Test
    fun aStoppedAttemptWhoseThreadHasNotEndedCancelsNothingAhead() {
        val inEnsure = CountDownLatch(1)
        val go = CountDownLatch(1)
        backend.onEnsure = { profile, _ ->
            if (profile.id == "p1") {
                inEnsure.countDown()
                check(go.await(5, TimeUnit.SECONDS))
            }
            profile.alias
        }
        val first = connections.openSftp(owner, "p1")
        val opening = run(first)
        assertTrue(inEnsure.await(5, TimeUnit.SECONDS))
        val behind = connections.openSftp(other, "p2")
        val behindResult = LinkedBlockingQueue<OpenResult<SftpHandle>>()
        val awaiting = CountDownLatch(1)
        Thread {
            awaiting.countDown()
            behindResult.put(behind.await())
        }.start()
        assertTrue(awaiting.await(5, TimeUnit.SECONDS))
        waitFor { connections.lineWaits >= 1 }
        // In the connections' lock, so the waiting thread cannot end between the two calls.
        var once = true
        backend.onCurrentStamp = {
            if (once) {
                once = false
                behind.cancel()
                behind.cancelAhead(first.info)
            }
        }
        go.countDown()
        opening.result().opened()
        assertEquals(0, backend.tokens[0].cancels.get())
        assertEquals(StopReason.UserCancel, checkNotNull(behindResult.poll(5, TimeUnit.SECONDS)).stop())
    }

    @Test
    fun aCancelRightAfterTheAdmissionClosesTheCancelHandleOnce() {
        lateinit var cancelNow: () -> Unit
        connections.onAdmitted = { cancelNow() }
        // The owner goes away after the admission left the lock, before it returned.
        cancelNow = { connections.release(owner) }
        val gone = connections.openSftp(owner, "p1")
        assertEquals(StopReason.OwnerGone, gone.await().stop())
        // A refused admission closes it once too; another owner, as the released one stays out.
        cancelNow = {}
        connections.beginCleanup()
        connections.endCleanup(nextForeground = false)
        assertEquals(StopReason.Background, connections.openSftp(other, "p1").await().stop())
        assertEquals(listOf(1, 1), backend.tokens.map { it.closes.get() })
    }

    @Test
    fun anEndReadAfterTheOwnerClosedIsNotKept() {
        val exec = connections.openExec(owner, "p1", "git log", LIMIT).await().opened()
        val port = backend.execs.single()
        port.onNext = { ExecEventRecord.Exit(ExitRecord.Code(0u)) }
        // The owner's close ends after the read came back and was found open.
        exec.afterRead = { exec.close() }
        assertEquals(ExecRead.Closed(CloseReason.Owner), exec.next(null))
        assertNull(exec.end)
        assertEquals(CloseReason.Owner, exec.closedFor)
        // The same for a failure.
        val failing = connections.openExec(owner, "p2", "git log", LIMIT).await().opened()
        backend.execs[1].onNext = { throw ExecFailure.ChannelTimeout(Duration.ofSeconds(30)) }
        failing.afterRead = { failing.close() }
        assertEquals(ExecRead.Closed(CloseReason.Owner), failing.next(null))
        assertNull(failing.end)
    }

    @Test
    fun theLimitCountsFromTheOpen() {
        val clock = FakeClock()
        val timed = SshConnections(backend, prompts, turns, clock, timer)
        timed.admit()
        // Ten seconds pass between the library's open and the hand-over: the limit started before.
        backend.onCurrentStamp = { if (backend.execs.isNotEmpty()) clock.now.set(Duration.ofSeconds(10).toNanos()) }
        timed.openExec(owner, "p1", "git log", Duration.ofSeconds(30)).await().opened()
        assertEquals(Duration.ofSeconds(30), timer.tasks.single().delay)
    }

    @Test
    fun aCommandWhoseLimitCannotStartIsNotHandedOver() {
        val refusing =
            SshConnections(backend, prompts, turns, SshPromptBroker.Clock.SYSTEM) { _, _ ->
                error("no timer for the test")
            }
        refusing.admit()
        assertThrows(IllegalStateException::class.java) {
            refusing.openExec(owner, "p1", "git log", LIMIT).await()
        }
        assertEquals(emptyList<SshHandle>(), refusing.openHandles)
        assertEquals(listOf("exec1 forceClose", "exec1 close"), log.takeLast(2))
    }

    @Test
    fun aLimitLongerThanNanosecondsCanHoldIsScheduled() {
        val cancel = SshTimer.SYSTEM.schedule(Duration.ofSeconds(Long.MAX_VALUE)) {}
        cancel()
    }

    @Test
    fun aCancelOrTheDeadlineWinsOverAScreenThatThrew() {
        lateinit var attempt: SshConnections.Attempt<SftpHandle>
        connections.passphraseScreen =
            object : PassphraseScreen {
                override fun show(request: PassphraseRequest) {
                    attempt.cancel()
                    error("no window for the test")
                }

                override fun hide(request: PassphraseRequest) = Unit
            }
        val thrown = LinkedBlockingQueue<Throwable>()
        backend.onEnsure = { profile, passphrase ->
            try {
                passphrase("k")
            } catch (e: Throwable) {
                thrown.put(e)
                throw e
            }
            profile.alias
        }
        attempt = connections.openSftp(owner, "p1")
        assertEquals(StopReason.UserCancel, run(attempt).result().stop())
        assertTrue(thrown.poll(5, TimeUnit.SECONDS) is java.util.concurrent.CancellationException)
        // The time ends while the screen fails.
        val clock = FakeClock()
        val timed = SshConnections(backend, prompts, turns, clock, timer)
        timed.admit()
        timed.passphraseScreen =
            object : PassphraseScreen {
                override fun show(request: PassphraseRequest) {
                    clock.now.addAndGet(prompts.timeout.toNanos() + 1)
                    error("no window for the test")
                }

                override fun hide(request: PassphraseRequest) = Unit
            }
        backend.onEnsure = { profile, passphrase ->
            passphrase("k")
            profile.alias
        }
        assertEquals(StopReason.PassphraseTimedOut, timed.openSftp(owner, "p1").await().stop())
    }

    @Test
    fun twoNoticesToOneOwnerThatEachReleaseItReturn() {
        val bothIn = CountDownLatch(2)
        lateinit var screen: SshOwner
        // A screen that goes away on any notice, told on two threads at once.
        screen =
            SshOwner {
                bothIn.countDown()
                check(bothIn.await(5, TimeUnit.SECONDS))
                connections.release(screen)
            }
        connections.openSftp(screen, "p1").await().opened()
        val told = CountDownLatch(2)
        repeat(2) {
            daemon {
                connections.notifyEach(ownerSet(setOf(screen)), SshNotice.NetworkMissing)
                told.countDown()
            }
        }
        assertTrue(told.await(5, TimeUnit.SECONDS))
        assertTrue(connections.openHandles.isEmpty())
    }

    @Test
    fun twoNoticesThatReleaseEachOthersOwnerOnTwoThreadsReturn() {
        val bothIn = CountDownLatch(2)
        val screens = arrayOfNulls<SshOwner>(2)
        for (i in 0..1) {
            screens[i] =
                SshOwner {
                    bothIn.countDown()
                    check(bothIn.await(5, TimeUnit.SECONDS))
                    connections.release(checkNotNull(screens[1 - i]))
                }
        }
        val (a, b) = screens.map { checkNotNull(it) }
        connections.openSftp(a, "p1").await().opened()
        connections.openSftp(b, "p2").await().opened()
        val told = CountDownLatch(2)
        for (screen in listOf(a, b)) {
            daemon {
                connections.notifyEach(ownerSet(setOf(screen)), SshNotice.NetworkMissing)
                told.countDown()
            }
        }
        assertTrue(told.await(5, TimeUnit.SECONDS))
        assertTrue(connections.openHandles.isEmpty())
    }

    @Test
    fun anOpenFromANoticeWhileItsOwnerIsReleasedStartsNothing() {
        val inNotice = CountDownLatch(1)
        val go = CountDownLatch(1)
        val heard = CopyOnWriteArrayList<SshNotice>()
        val reopened = LinkedBlockingQueue<SshConnections.Attempt<SftpHandle>>()
        lateinit var screen: SshOwner
        screen =
            SshOwner { notice ->
                heard += notice
                if (notice is SshNotice.CanReopen) {
                    inNotice.countDown()
                    check(go.await(5, TimeUnit.SECONDS))
                    // The screen opens again, as the notice lets it.
                    reopened.put(connections.openSftp(screen, "p1"))
                }
            }
        connections.openSftp(screen, "p1").await().opened()
        val telling = daemon { connections.notifyOwners(SshNotice.CanReopen(ReopenReason.Foreground)) }
        assertTrue(inNotice.await(5, TimeUnit.SECONDS))
        val releasing = daemon { connections.release(screen) }
        // The release took the owner out and waits for the notice.
        waitFor { connections.releaseWaits >= 1 }
        go.countDown()
        telling.join(5000)
        releasing.join(5000)
        assertFalse(telling.isAlive || releasing.isAlive)
        val again = checkNotNull(reopened.poll(5, TimeUnit.SECONDS))
        assertEquals(StopReason.OwnerGone, again.await().stop())
        assertEquals(0, connections.attemptCount)
        assertTrue(connections.openHandles.isEmpty())
        heard.clear()
        connections.notifyOwners(SshNotice.NetworkMissing)
        assertEquals(emptyList<SshNotice>(), heard)
    }

    @Test
    fun aNoticeToAnEqualOwnerInsideANoticeKeepsTheOuterMark() {
        val outer = Named("screen")
        val inner = Named("screen")
        val innerDone = CountDownLatch(1)
        val go = CountDownLatch(1)
        outer.then = {
            // The outer notice tells the inner owner on the same thread, then goes on.
            connections.notifyEach(ownerSet(setOf(inner)), SshNotice.NetworkMissing)
            innerDone.countDown()
            check(go.await(5, TimeUnit.SECONDS))
        }
        connections.openSftp(outer, "p1").await().opened()
        connections.openSftp(inner, "p2").await().opened()
        val telling = daemon { connections.notifyEach(ownerSet(setOf(outer)), SshNotice.NetworkMissing) }
        assertTrue(innerDone.await(5, TimeUnit.SECONDS))
        val releasing = daemon { connections.release(outer) }
        // It waits for the outer notice, which still runs, unless the inner one took its mark.
        waitFor { !releasing.isAlive || connections.releaseWaits >= 1 }
        val waited = releasing.isAlive
        go.countDown()
        telling.join(5000)
        releasing.join(5000)
        assertTrue(waited)
        assertEquals(listOf<SshNotice>(SshNotice.NetworkMissing), inner.heard)
    }

    @Test
    fun twoRemovesOfOneProfileTellTheCloseOnce() {
        val heard = CopyOnWriteArrayList<SshNotice>()
        val screen = SshOwner { heard += it }
        connections.openSftp(screen, "p1").await().opened()
        val inClose = CountDownLatch(1)
        val go = CountDownLatch(1)
        backend.sftps.single().onForceClose = {
            inClose.countDown()
            check(go.await(5, TimeUnit.SECONDS))
        }
        val store = Store(ProfileSave.Published)
        val first = threads.submit<ProfileRemoval> { connections.removeProfile(store, "p1") }
        assertTrue(inClose.await(5, TimeUnit.SECONDS))
        val handle = connections.openHandles.single()
        val second = threads.submit<ProfileRemoval> { connections.removeProfile(store, "p1") }
        // The second remove waits for the release the first one runs.
        waitFor { handle.releaseAwaits >= 1 }
        go.countDown()
        first.get(5, TimeUnit.SECONDS)
        second.get(5, TimeUnit.SECONDS)
        assertEquals(1, log.count { it == "sftp1 forceClose" })
        assertEquals(listOf<SshNotice>(SshNotice.Closed(CloseReason.ProfileRemoved)), heard)
    }

    @Test
    fun aCleanupThatBeginsWhileTheProfileIsReadRegistersNothing() {
        backend.onProfile = { connections.beginCleanup() }
        assertEquals(StopReason.Background, connections.openSftp(owner, "p1").await().stop())
        assertTrue(log.none { it.startsWith("ensure") })
    }

    @Test
    fun aPassphraseAskedWithNoScreenAfterTheCleanupBeganStops() {
        connections.passphraseScreen = null
        val asked = LinkedBlockingQueue<Result<CharArray?>>()
        backend.onEnsure = { profile, passphrase ->
            connections.beginCleanup()
            asked.put(runCatching { passphrase("k") })
            profile.alias
        }
        assertEquals(StopReason.Background, connections.openSftp(owner, "p1").await().stop())
        val answer = checkNotNull(asked.poll(5, TimeUnit.SECONDS)).exceptionOrNull()
        assertTrue(answer is java.util.concurrent.CancellationException)
    }

    @Test
    fun aCancelAheadAfterTheCleanupBeganCancelsNothing() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockOpens(entered, release)
        val ahead = connections.openSftp(owner, "p1")
        val running = run(ahead)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val behind = connections.openSftp(other, "p2")
        assertEquals(AttemptStatus.Waiting(ahead.info), behind.status.value)
        connections.beginCleanup()
        // The screen behind acts on the attempt it showed, after the cleanup began.
        behind.cancelAhead(ahead.info)
        connections.cancelAll(StopReason.Background)
        release.countDown()
        assertEquals(StopReason.Background, running.result().stop())
    }

    @Test
    fun anOwnCancelAfterTheCleanupBeganKeepsTheBackground() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockOpens(entered, release)
        val attempt = connections.openSftp(owner, "p1")
        val running = run(attempt)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        connections.beginCleanup()
        // The screen's own cancel comes after the cleanup began and before it stops the attempts.
        attempt.cancel()
        assertEquals(0, backend.tokens[0].cancels.get())
        // An attempt that came during the cleanup is held, and its own cancel is the user's.
        val held = connections.openSftp(other, "p2")
        held.cancel()
        assertEquals(StopReason.UserCancel, held.await().stop())
        connections.cancelAll(StopReason.Background)
        release.countDown()
        assertEquals(StopReason.Background, running.result().stop())
    }

    @Test
    fun aProfileChangeAfterTheCleanupBeganLeavesItsAttemptToTheCleanup() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockOpens(entered, release)
        val running = run(connections.openSftp(owner, "p1"))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        connections.beginCleanup()
        // The profile changes after the cleanup began and before it stops the attempts.
        connections.renameProfile(Store(ProfileSave.Published), "p1", "box-2")
        assertEquals(0, backend.tokens[0].cancels.get())
        connections.cancelAll(StopReason.Background)
        release.countDown()
        assertEquals(StopReason.Background, running.result().stop())
    }

    @Test
    fun aHandOverCheckThatThrowsFreesTheOpenedHandle() {
        // The read of the stamp before the library's open works; the one before the hand-over throws.
        backend.onCurrentStamp = {
            if (backend.sftps.isNotEmpty() || backend.execs.isNotEmpty()) error("stamp")
        }
        val sftp = runCatching { connections.openSftp(owner, "p1").await() }.exceptionOrNull()
        assertTrue(sftp is IllegalStateException)
        assertEquals(1, log.count { it == "sftp1 close" })
        backend.sftps.clear()
        val exec = runCatching { connections.openExec(owner, "p1", "git log", LIMIT).await() }.exceptionOrNull()
        assertTrue(exec is IllegalStateException)
        assertEquals(1, log.count { it == "exec1 close" })
        assertTrue(timer.tasks.single().cancelled)
        assertTrue(connections.openHandles.isEmpty())
    }

    @Test
    fun theLimitRunsWhileTheHandOverWaits() {
        val inCheck = CountDownLatch(1)
        val go = CountDownLatch(1)
        backend.onCurrentStamp = {
            if (backend.execs.isNotEmpty() && inCheck.count > 0) {
                inCheck.countDown()
                check(go.await(5, TimeUnit.SECONDS))
            }
        }
        val opening = run(connections.openExec(owner, "p1", "git log", LIMIT))
        assertTrue(inCheck.await(5, TimeUnit.SECONDS))
        // The check before the hand-over is held up, and the limit already runs.
        timer.tasks.single().run()
        assertEquals("exec1 forceClose", log.last())
        go.countDown()
        assertEquals(AppStopReason.AppTimeout, opening.result().opened().appStop)
    }

    @Test
    fun theEndReadAfterACloseIsTheEndTheReadMarked() {
        val exec = connections.openExec(owner, "p1", "git log", LIMIT).await().opened()
        backend.execs.single().onNext = { ExecEventRecord.Exit(ExitRecord.Code(0u)) }
        val marked = CountDownLatch(1)
        val go = CountDownLatch(1)
        exec.onEndMarked = {
            marked.countDown()
            check(go.await(5, TimeUnit.SECONDS))
        }
        val reading = daemon { exec.next(null) }
        assertTrue(marked.await(5, TimeUnit.SECONDS))
        // The owner closes while the read has marked the end and not kept it yet, then reads the
        // end, on a thread of its own: the close may return at once or wait for the end to be kept.
        val seen = LinkedBlockingQueue<List<Any?>>()
        val closing =
            daemon {
                exec.close()
                seen.put(listOf(exec.closedFor, exec.end))
            }
        // A close that returns at once has read the end within the second; a close that waits for
        // the end to be kept, in any way, is still in it then, and the read keeps the end on go.
        closing.join(1000)
        go.countDown()
        assertEquals(
            listOf<Any?>(CloseReason.Ended, ExecEnd.Exit(ExitRecord.Code(0u))),
            seen.poll(5, TimeUnit.SECONDS),
        )
        reading.join(5000)
    }

    @Test
    fun outputOrNoEventReadWhileTheOwnerClosedIsNotGiven() {
        val reads = listOf(ExecEventRecord.Stdout(byteArrayOf(1)), ExecEventRecord.Stderr(byteArrayOf(2)), null)
        for (event in reads) {
            val exec = connections.openExec(owner, "p1", "git log", LIMIT).await().opened()
            val inRead = CountDownLatch(1)
            val go = CountDownLatch(1)
            backend.execs.last().onNext = {
                inRead.countDown()
                check(go.await(5, TimeUnit.SECONDS))
                event
            }
            val read = threads.submit<ExecRead> { exec.next(null) }
            assertTrue(inRead.await(5, TimeUnit.SECONDS))
            exec.close()
            go.countDown()
            assertEquals(ExecRead.Closed(CloseReason.Owner), read.get(5, TimeUnit.SECONDS))
        }
    }

    private fun discovery(kind: DiscoveryFailureKind) = HandshakeFailure.Discovery(kind, 2, null)

    @Test
    fun theTerminalBelongsToTheProfileAndClosesOnceInTheBackground() {
        val handle = connections.openTerminal(owner, "p1", ShellTarget(80, 24)).await().opened()
        assertEquals("terminal box profile=p1 attempts=1", log.last())
        assertSame(handle, connections.openHandles.single())
        log.clear()
        connections.beginCleanup()
        assertEquals(setOf(owner), connections.closeAll(CloseReason.Background))
        handle.close()
        assertEquals(CloseReason.Background, handle.closedFor)
        assertEquals(listOf("terminal stop", "terminal close"), log.toList())
        assertTrue(connections.openHandles.isEmpty())
    }

    @Test
    fun aWorkspaceUsesTheSameDiscoveryFallbackAndProfileAsItsOverview() {
        backend.onOpen = { alias, _ ->
            if (alias == "box") throw discovery(DiscoveryFailureKind.REMOTE_INSTANCE_NOT_RUNNING)
        }
        val target = WorkspaceTarget("peer", 3u, 7u, 80, 24)
        connections.openTerminal(owner, "p1", target).await().opened()
        assertEquals(
            listOf(
                "terminal box profile=p1 attempts=1",
                "terminal ${SshTargets.portOnlyAliasOf("box")} profile=p1 attempts=1",
            ),
            log.filter { it.startsWith("terminal ") },
        )
        connections.release(owner)
        assertTrue(connections.openHandles.isEmpty())
    }

    @Test
    fun aRequestChannelIsOpenedForTheProfileAndHandedOverOutsideTheTable() {
        val port = connections.openRequest(owner, "p1").await().opened()
        assertSame(backend.requests.single(), port)
        assertEquals(
            listOf("prepare", "profile p1", "ensure box", "openRequest box name=box peer=p1 attempts=1"),
            log.toList(),
        )
        assertEquals(emptyList<SshHandle>(), connections.openHandles)
        assertEquals(0, connections.attemptCount)
        val token = backend.tokens.single()
        assertEquals(1, token.closes.get())

        // The app's side and the owner going do not end it: its owner does.
        connections.beginCleanup()
        connections.closeAll(CloseReason.Background)
        connections.endCleanup(nextForeground = false)
        connections.release(owner)
        assertTrue(log.none { it.startsWith("request1") })
    }

    @Test
    fun noRecordOnTheRemoteAsksTheBarePortOnce() {
        for (kind in listOf(DiscoveryFailureKind.REMOTE_INSTANCE_NOT_RUNNING, DiscoveryFailureKind.PORT_PARSE_FAILED)) {
            log.clear()
            backend.onRequest = { alias ->
                throw if (alias == "box") discovery(kind) else HandshakeFailure.PeerTooOld(TooOld.PORT_ONLY_DISCOVERY)
            }
            val result = connections.openRequest(owner, "p1").await()
            assertEquals(
                listOf(
                    "openRequest box name=box peer=p1 attempts=1",
                    "openRequest ${SshTargets.portOnlyAliasOf("box")} name=box peer=p1 attempts=1",
                ),
                log.filter { it.startsWith("openRequest") },
            )
            val cause = ((result.failure() as OpenFailure.Ssh).cause as SshCause.PeerUnverified).failure
            assertEquals(TooOld.PORT_ONLY_DISCOVERY, (cause as HandshakeFailure.PeerTooOld).evidence)
            assertTrue((result as OpenResult.Failed).registered != null)
        }
    }

    @Test
    fun theBarePortFailureIsTheOneGiven() {
        backend.onRequest = { alias ->
            throw if (alias == "box") {
                discovery(DiscoveryFailureKind.REMOTE_INSTANCE_NOT_RUNNING)
            } else {
                discovery(DiscoveryFailureKind.REMOTE_INSTANCE_EXITED)
            }
        }
        val result = connections.openRequest(owner, "p1").await()
        assertEquals(SshCause.RemoteExited(2), (result.failure() as OpenFailure.Ssh).cause)
    }

    @Test
    fun otherFailuresAndAProfileWithoutABarePortTargetAskNothingMore() {
        val once =
            listOf(
                discovery(DiscoveryFailureKind.TIMED_OUT),
                discovery(DiscoveryFailureKind.SSH_CONNECTION_FAILED),
                discovery(DiscoveryFailureKind.REMOTE_INSTANCE_EXITED),
                HandshakeFailure.PeerTooOld(TooOld.V1_ACK),
                HandshakeFailure.PeerKeyMismatch("a".repeat(64), "b".repeat(64)),
            )
        for (failure in once) {
            log.clear()
            backend.onRequest = { throw failure }
            assertTrue(connections.openRequest(owner, "p1").await().failure() is OpenFailure.Ssh)
            assertEquals(1, log.count { it.startsWith("openRequest") })
        }
        log.clear()
        backend.portOnly = { null }
        backend.onRequest = { throw discovery(DiscoveryFailureKind.REMOTE_INSTANCE_NOT_RUNNING) }
        assertEquals(
            SshCause.RemoteNotRunning(2),
            (connections.openRequest(owner, "p1").await().failure() as OpenFailure.Ssh).cause,
        )
        assertEquals(1, log.count { it.startsWith("openRequest") })
    }

    @Test
    fun aStopBeforeTheBarePortAsksNothingMore() {
        backend.onRequest = { alias ->
            if (alias == "box") {
                connections.cancelAll(StopReason.NetworkChanged)
                throw discovery(DiscoveryFailureKind.REMOTE_INSTANCE_NOT_RUNNING)
            }
        }
        assertEquals(StopReason.NetworkChanged, connections.openRequest(owner, "p1").await().stop())
        assertEquals(1, log.count { it.startsWith("openRequest") })
        assertTrue(backend.requests.isEmpty())
    }

    @Test
    fun aRequestChannelThatComesBackLateIsEndedAtOnce() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockOpens(entered, release)
        val opening = run(connections.openRequest(owner, "p1"))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        // The background stops it while the library opens, and takes back the questions.
        connections.beginCleanup()
        connections.cancelAll(StopReason.Background)
        val token = backend.tokens.single()
        assertEquals(1, token.cancels.get())
        release.countDown()
        assertEquals(StopReason.Background, opening.result().stop())
        assertEquals(listOf("request1 finish", "request1 close"), log.filter { it.startsWith("request1") })
        assertEquals(0, prompts.runningAttempts)
    }

    @Test
    fun aRequestChannelWhoseRegistrationChangedIsEndedAtOnce() {
        backend.onRequest = { backend.reregister("p1") }
        assertEquals(StopReason.RegistrationChanged, connections.openRequest(owner, "p1").await().stop())
        assertEquals(listOf("request1 finish", "request1 close"), log.filter { it.startsWith("request1") })
    }
}
