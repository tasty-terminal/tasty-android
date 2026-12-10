package dev.tasty.android.ui.remote

import dev.tasty.android.core.ProfileShell
import dev.tasty.android.net.AppStopReason
import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.AttemptStatus
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.ExecRead
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.ReopenReason
import dev.tasty.android.net.SshNotice
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.StopReason
import dev.tasty.android.remote.git.CommandKind
import dev.tasty.android.remote.git.ConnectionValue
import dev.tasty.android.remote.git.ExecSource
import dev.tasty.android.remote.git.FakeExec
import dev.tasty.android.remote.git.Fixtures.bytes
import dev.tasty.android.remote.git.GitBackend
import dev.tasty.android.remote.git.GitFault
import dev.tasty.android.remote.git.GitView
import dev.tasty.android.remote.git.HostHop
import dev.tasty.android.remote.git.InspectUse
import dev.tasty.android.remote.git.Inspected
import dev.tasty.android.remote.git.PathScheme
import dev.tasty.android.remote.git.ProbeMemory
import dev.tasty.android.remote.git.RemoteGit
import dev.tasty.android.remote.git.RepoRefusal
import dev.tasty.android.remote.git.RepoState
import dev.tasty.android.remote.git.ShellKind
import dev.tasty.android.remote.git.ShellProbe
import dev.tasty.android.remote.git.StatusRecord
import dev.tasty.android.remote.git.UnavailableReason
import dev.tasty.android.remote.git.WorktreeEntry
import dev.tasty.android.remote.git.WorktreeValidity
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.ExecFailure
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** The rules of the Git page, with a fake line in place of the connections. */
class GitPageModelTest {
    private val here = ConnectionValue(HostHop("box.example", 22, "me"), emptyList(), 1u)
    private val top = "/srv/work/repo"

    /** A command's open that waits until the test or a cancel ends it. */
    private class Held : GitAttempt {
        override val status = MutableStateFlow<AttemptStatus>(AttemptStatus.Waiting(null))
        val result = CompletableFuture<OpenResult<ExecSource>>()

        override fun cancel() {
            result.complete(OpenResult.Stopped(StopReason.UserCancel))
        }

        override fun cancelAhead(ahead: AttemptInfo) = Unit
    }

    private class Reply(
        val part: String,
        val result: (Held) -> OpenResult<ExecSource>,
    )

    /**
     * The app's side: one profile whose commands answer from [replies], the last added first. Each
     * open is told to the page as its attempt, so the page's cancel ends a held one.
     */
    private inner class Backend : GitBackend {
        val replies = CopyOnWriteArrayList<Reply>()
        val sent = CopyOnWriteArrayList<String>()

        @Volatile var probe: (Held) -> OpenResult<ExecSource> = { ran(bytes("probe-auto-bash.out")) }

        /** The reading of each command before it opens, as the page that owns it hears of it. */
        @Volatile var reading: (command: String, watch: GitAttemptWatch) -> Inspected =
            { _, _ -> Inspected.Value(here) }

        fun reply(
            part: String,
            result: (Held) -> OpenResult<ExecSource>,
        ) {
            replies.add(0, Reply(part, result))
        }

        /** The next command with [part] waits on its open; the future gives that open once it came. */
        fun hold(part: String): CompletableFuture<Held> {
            val came = CompletableFuture<Held>()
            val after = replies.firstOrNull { it.part == part }
            reply(part) { attempt ->
                if (came.complete(attempt)) {
                    attempt.result.get(5, TimeUnit.SECONDS)
                } else {
                    after?.result?.invoke(attempt) ?: error("no reply after the held one")
                }
            }
            return came
        }

        override fun shellOf(profileId: String) = ProfileShell.AUTO

        override fun configGeneration(): ULong = 1u

        override fun inspect(
            owner: SshOwner,
            profileId: String,
            command: String,
            use: InspectUse,
            generation: ULong,
        ) = reading(command, owner as GitAttemptWatch)

        override fun exec(
            owner: SshOwner,
            profileId: String,
            command: String,
            limit: Duration,
        ): OpenResult<ExecSource> {
            sent += command
            val watch = owner as GitAttemptWatch
            val answer = if (command == ShellProbe.AUTO) probe else replies.first { it.part in command }.result
            val attempt = Held()
            watch.started(attempt)
            val result = answer(attempt)
            if (result is OpenResult.Opened) watch.opened { reason -> result.value.stop(reason) }
            return result
        }
    }

    private inner class Line : GitLine {
        val backend = Backend()
        override val git = RemoteGit(backend, ProbeMemory())

        @Volatile var sftp: ConnectionValue? = here

        @Volatile var validity: (List<WorktreeEntry>) -> List<WorktreeValidity> = { it.map { WorktreeValidity.Folder } }

        val released = CopyOnWriteArrayList<SshOwner>()

        @Volatile var foreground = true

        override fun sftpValue(
            owner: GitPageModel,
            profileId: String,
        ) = sftp

        override fun checkWorktrees(
            owner: GitPageModel,
            profileId: String,
            entries: List<WorktreeEntry>,
            scheme: PathScheme?,
        ) = validity(entries)

        override fun release(owner: GitPageModel) {
            released += owner
        }

        override fun foreground() = foreground
    }

    private val line = Line()
    private val backend get() = line.backend
    private val page = GitPageModel("p1", "~/work/repo", line)

    @After
    fun end() = page.end()

    private fun ran(
        stdout: ByteArray,
        code: Int = 0,
        stderr: ByteArray = ByteArray(0),
    ): OpenResult<ExecSource> = OpenResult.Opened(FakeExec.ran(stdout, code, stderr))

    private fun aWorkTree() = backend.reply(" rev-parse ") { ran("false\ntrue\n$top\n".toByteArray()) }

    private fun waitFor(what: (GitPageState) -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!what(page.state.value)) {
            check(System.nanoTime() < until) { "timed out; state ${page.state.value}" }
            Thread.sleep(5)
        }
    }

    private fun failure(stage: GitStage) = (stage as? GitStage.Failed)?.failure?.fault

    @Test
    fun thePageOpensOnStatusAfterTheProbeAndThePath() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        page.start()
        waitFor { it.content is ViewContent.Status }
        val state = page.state.value
        assertEquals(GitStage.Ready(RepoState.WorkTree(top)), state.stage)
        assertEquals(GitView.Status, state.selected)
        assertEquals(ShellKind.Posix, state.head?.shell)
        assertFalse(state.head!!.set)
        assertEquals(6, (state.content as ViewContent.Status).status.entries.size)
        // The typed home path is read from the home the commands run in.
        assertTrue(backend.sent.last().contains("work/repo"))
        assertFalse(backend.sent.any { "~" in it && " status " in it })
    }

    @Test
    fun aRepositoryWithoutAWorkTreeOpensOnLogWithStatusOff() {
        backend.reply(" rev-parse ") { ran("true\nfalse\n".toByteArray()) }
        backend.reply(" log ") { ran(bytes("log.out")) }
        page.start()
        waitFor { it.content is ViewContent.Log }
        val state = page.state.value
        assertEquals(GitView.Log, state.selected)
        assertEquals(mapOf(GitView.Status to ViewOff.NoWorkTree), state.off)
        page.select(GitView.Status)
        assertEquals(GitView.Log, page.state.value.selected)
    }

    @Test
    fun aPathGitRefusesFailsThePageWithoutViews() {
        backend.reply(" rev-parse ") { ran(ByteArray(0), 128, bytes("missing.err")) }
        page.start()
        waitFor { it.stage is GitStage.Failed }
        assertEquals(GitFault.Repository(RepoRefusal.PathMissing), failure(page.state.value.stage))
        assertEquals(null, page.state.value.selected)
    }

    @Test
    fun aHostWithoutGitFailsThePageBeforeAnyCommand() {
        backend.probe = { ran(bytes("probe-auto-nogit.out")) }
        page.start()
        waitFor { it.stage is GitStage.Failed }
        assertEquals(GitFault.Unavailable(UnavailableReason.GitMissing), failure(page.state.value.stage))
        assertEquals(listOf(ShellProbe.AUTO), backend.sent.toList())
    }

    @Test
    fun aCancelWhileThePageOpensClosesIt() {
        val came = CompletableFuture<Held>()
        backend.probe = { attempt ->
            came.complete(attempt)
            attempt.result.get(5, TimeUnit.SECONDS)
        }
        page.start()
        came.get(5, TimeUnit.SECONDS)
        page.cancel()
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!page.closed.value) {
            check(System.nanoTime() < until) { "not closed; state ${page.state.value}" }
            Thread.sleep(5)
        }
        assertTrue(page.state.value.stage !is GitStage.Failed)
    }

    private fun awaitClosed() {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!page.closed.value) {
            check(System.nanoTime() < until) { "not closed; state ${page.state.value}" }
            Thread.sleep(5)
        }
    }

    @Test
    fun aCancelWhileTheFirstViewWaitsForItsConnectionClosesThePage() {
        aWorkTree()
        val held = backend.hold(" status ")
        page.start()
        held.get(5, TimeUnit.SECONDS)
        waitFor { it.stage is GitStage.Ready && it.content is ViewContent.Running }
        page.cancel()
        awaitClosed()
        assertTrue(page.state.value.content !is ViewContent.Failed)
    }

    /** A command that runs until the app stops it, then ends as cancelled; [reading] completes at its first read. */
    private class Running : ExecSource {
        private val stopped = CompletableFuture<AppStopReason>()
        val reading = CompletableFuture<Unit>()

        override fun next(timeout: Duration?): ExecRead {
            reading.complete(Unit)
            val reason = runCatching { stopped.get(timeout?.toMillis() ?: 0, TimeUnit.MILLISECONDS) }.getOrNull()
            return if (reason == null) ExecRead.Waiting else ExecRead.Failed(ExecFailure.Cancelled())
        }

        override fun stop(reason: AppStopReason) {
            stopped.complete(reason)
        }

        override val appStop: AppStopReason? get() = stopped.getNow(null)

        override fun close() = Unit
    }

    @Test
    fun aCancelOnceTheFirstViewRunsLeavesTheViewCancelled() {
        aWorkTree()
        val command = Running()
        backend.reply(" status ") { OpenResult.Opened(command) }
        page.start()
        // The command is read once its connection opened and the page has its stop.
        command.reading.get(5, TimeUnit.SECONDS)
        page.cancel()
        waitFor { it.content is ViewContent.Failed }
        val failed = page.state.value.content as ViewContent.Failed
        assertEquals(GitFault.AppStopped(AppStopReason.UserCancel), failed.failure.fault)
        assertFalse(page.closed.value)
    }

    /**
     * Readings of the commands with [part] register the host first, in line as the real one is,
     * until a cancel ends that wait: the future gives the registration once it waits.
     */
    private fun holdRegistration(part: String): CompletableFuture<Held> {
        val came = CompletableFuture<Held>()
        backend.reading = { command, watch ->
            if (part !in command) {
                Inspected.Value(here)
            } else {
                val prepare = Held()
                watch.started(prepare)
                came.complete(prepare)
                val ended = prepare.result.get(5, TimeUnit.SECONDS)
                if (ended is OpenResult.Stopped) Inspected.Cancelled else Inspected.Value(here)
            }
        }
        return came
    }

    @Test
    fun aCancelWhileTheFirstViewWaitsForItsRegistrationClosesThePageWithNoCommand() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        val prepare = holdRegistration(" status ")
        page.start()
        prepare.get(5, TimeUnit.SECONDS)
        page.cancel()
        awaitClosed()
        assertFalse(backend.sent.any { " status " in it })
        assertTrue(page.state.value.content !is ViewContent.Failed)
    }

    @Test
    fun aCancelAfterThePathCheckEndedBeforeTheFirstViewStartsClosesThePage() {
        aWorkTree()
        val status = CompletableFuture<OpenResult<ExecSource>>()
        backend.reply(" status ") { attempt ->
            attempt.result.get(5, TimeUnit.SECONDS).also { status.complete(it) }
        }
        // The first view's reading has not begun its registration: the path check's command is the last there was.
        val between = CompletableFuture<Unit>()
        val go = CompletableFuture<Unit>()
        backend.reading = { command, _ ->
            if (" status " in command) {
                between.complete(Unit)
                go.get(5, TimeUnit.SECONDS)
            }
            Inspected.Value(here)
        }
        page.start()
        between.get(5, TimeUnit.SECONDS)
        page.cancel()
        go.complete(Unit)
        awaitClosed()
        // The first view's open stopped as it started: its command never opened.
        assertEquals(OpenResult.Stopped(StopReason.UserCancel), status.get(5, TimeUnit.SECONDS))
        assertTrue(page.state.value.content !is ViewContent.Failed)
    }

    @Test
    fun aFirstViewCommandThatOpensAfterTheCancelStopsAtOnceAndThePageCloses() {
        aWorkTree()
        val command = Running()
        val waits = CompletableFuture<Held>()
        val go = CompletableFuture<Unit>()
        // The open ends as opened although the cancel came just before: the two crossed.
        backend.reply(" status ") { attempt ->
            waits.complete(attempt)
            go.get(5, TimeUnit.SECONDS)
            OpenResult.Opened(command)
        }
        page.start()
        waits.get(5, TimeUnit.SECONDS)
        page.cancel()
        go.complete(Unit)
        awaitClosed()
        assertEquals(AppStopReason.UserCancel, command.appStop)
    }

    @Test
    fun aCancelWhileARunAgainWaitsForItsRegistrationLeavesTheViewCancelled() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        page.start()
        waitFor { it.content is ViewContent.Status }
        val prepare = holdRegistration(" status ")
        page.runAgain()
        prepare.get(5, TimeUnit.SECONDS)
        page.cancel()
        waitFor { it.content is ViewContent.Failed }
        val failed = page.state.value.content as ViewContent.Failed
        assertEquals(GitFault.Stopped(StopReason.UserCancel), failed.failure.fault)
        assertFalse(page.closed.value)
    }

    @Test
    fun aCancelUnderAViewLeavesTheViewCancelled() {
        aWorkTree()
        backend.reply(" status ") { OpenResult.Stopped(StopReason.UserCancel) }
        page.start()
        waitFor { it.content is ViewContent.Failed }
        val failed = page.state.value.content as ViewContent.Failed
        assertEquals(GitFault.Stopped(StopReason.UserCancel), failed.failure.fault)
        assertEquals(CommandKind.Status, failed.failure.kind)
        assertFalse(page.closed.value)
    }

    @Test
    fun runAgainKeepsTheViewWhileItRuns() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        page.start()
        waitFor { it.content is ViewContent.Status }
        val held = backend.hold(" status ")
        page.runAgain()
        val attempt = held.get(5, TimeUnit.SECONDS)
        waitFor { it.rerunning }
        assertTrue(page.state.value.content is ViewContent.Status)
        assertFalse(page.state.value.canRunAgain)
        attempt.result.complete(ran(bytes("status-conflict.out")))
        waitFor { !it.rerunning }
        assertTrue(page.state.value.content is ViewContent.Status)
    }

    @Test
    fun aResultThatComesAfterAnotherViewWasPickedIsDropped() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        backend.reply(" log ") { ran(bytes("log.out")) }
        val held = backend.hold(" status ")
        page.start()
        val attempt = held.get(5, TimeUnit.SECONDS)
        page.select(GitView.Log)
        waitFor { it.content is ViewContent.Log }
        attempt.result.complete(ran(bytes("status.out")))
        Thread.sleep(100)
        assertTrue(page.state.value.content is ViewContent.Log)
        assertEquals(GitView.Log, page.state.value.selected)
    }

    @Test
    fun aGitThatCannotListWorktreesTurnsTheViewOff() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        backend.reply(" worktree ") { ran(ByteArray(0), 129, bytes("worktree-unknown-option-git2.15.err")) }
        page.start()
        waitFor { it.content is ViewContent.Status }
        page.select(GitView.Worktrees)
        waitFor { GitView.Worktrees in it.off }
        waitFor { it.content is ViewContent.Status }
        assertEquals(ViewOff.WorktreesUnsupported, page.state.value.off[GitView.Worktrees])
        assertEquals(GitView.Status, page.state.value.selected)
    }

    @Test
    fun worktreesAreCheckedForExplorerOnlyWhenTheSftpSessionReachesTheSameHost() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        backend.reply(" worktree ") { ran(bytes("worktrees-z.out")) }
        page.start()
        waitFor { it.content is ViewContent.Status }
        page.select(GitView.Worktrees)
        waitFor { ((it.content as? ViewContent.Worktrees)?.way as? WorktreeWay.On)?.validity != null }
        val list = page.state.value.content as ViewContent.Worktrees
        assertEquals(list.worktrees.entries.size, (list.way as WorktreeWay.On).validity!!.size)

        line.sftp = here.copy(target = HostHop("other.example", 22, "me"))
        page.runAgain()
        waitFor { (it.content as? ViewContent.Worktrees)?.way is WorktreeWay.Off && !it.rerunning }
        val off = (page.state.value.content as ViewContent.Worktrees).way
        assertEquals(WorktreeWay.Off(UnavailableReason.SftpTargetDiffers), off)
    }

    @Test
    fun aWorktreeOpensInExplorerOnlyAtAFolderTheCheckFound() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        backend.reply(" worktree ") { ran(bytes("worktrees-z.out")) }
        line.validity = { entries ->
            entries.map { if (it.path.endsWith("wt-gone")) WorktreeValidity.Missing else WorktreeValidity.Folder }
        }
        page.start()
        waitFor { it.content is ViewContent.Status }
        // No worktree list shown: nothing opens.
        assertNull(page.explorerPath(0))
        page.select(GitView.Worktrees)
        waitFor { ((it.content as? ViewContent.Worktrees)?.way as? WorktreeWay.On)?.validity != null }
        assertEquals("/srv/work/repo", page.explorerPath(0))
        assertEquals("/srv/work/wt 한글", page.explorerPath(1))
        assertNull(page.explorerPath(3))
        assertNull(page.explorerPath(99))

        // SFTP reaches another host: no row opens, whatever the folders.
        line.sftp = here.copy(jumps = listOf(HostHop("jump.example", 22, "j")))
        page.runAgain()
        waitFor { (it.content as? ViewContent.Worktrees)?.way is WorktreeWay.Off && !it.rerunning }
        assertNull(page.explorerPath(0))
    }

    @Test
    fun aCommandClosedInTheBackgroundRunsAgainWhenTheAppComesBack() {
        aWorkTree()
        line.foreground = false
        var first = true
        backend.reply(" status ") { _ ->
            if (first) {
                first = false
                OpenResult.Stopped(StopReason.Background)
            } else {
                ran(bytes("status.out"))
            }
        }
        page.start()
        waitFor { it.content is ViewContent.Failed }
        line.foreground = true
        page.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        waitFor { it.content is ViewContent.Status }
        // Only once: a second notice runs nothing.
        val sent = backend.sent.size
        page.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        Thread.sleep(100)
        assertEquals(sent, backend.sent.size)
    }

    @Test
    fun aNetworkThatGoesAndComesBackShowsTheBandOnlyWhileItIsGone() {
        page.onNotice(SshNotice.NetworkMissing)
        assertTrue(page.state.value.noNetwork)
        page.onNotice(SshNotice.CanReopen(ReopenReason.NetworkReturned))
        assertFalse(page.state.value.noNetwork)
        assertTrue(page.state.value.networkBack)
    }

    @Test
    fun aDiffWhoseReadingLosesTheNetworkShowsTheWaitingBand() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        backend.reply(" diff ") { ran(bytes("diff-untracked.out"), code = 1) }
        page.start()
        waitFor { it.content is ViewContent.Status }
        val held = backend.hold(" diff ")
        page.openDiff(DiffTarget.File(untrackedOf(page.state.value)))
        val attempt = held.get(5, TimeUnit.SECONDS)
        waitFor { it.diff?.content is DiffContent.Running }
        page.onNotice(SshNotice.NetworkMissing)
        assertEquals(R.string.conn_no_network_title, connectionBand(page.state.value)?.title?.id)
        // A failed diff says it in its place.
        attempt.result.complete(OpenResult.Stopped(StopReason.NetworkLost))
        waitFor { it.diff?.content is DiffContent.Failed }
        assertEquals(null, connectionBand(page.state.value))
    }

    @Test
    fun anUntrackedFileOpensAsAddedLines() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        backend.reply(" diff ") { ran(bytes("diff-untracked.out"), code = 1) }
        page.start()
        waitFor { it.content is ViewContent.Status }
        val status = (page.state.value.content as ViewContent.Status).status
        val untracked = status.entries.first { it.record == StatusRecord.Untracked }
        page.openDiff(DiffTarget.File(untracked))
        waitFor { it.diff?.content is DiffContent.Loaded }
        assertTrue(backend.sent.last().contains("--no-index"))
        page.closeDiff()
        assertEquals(null, page.state.value.diff)
        assertTrue(page.state.value.content is ViewContent.Status)
    }

    @Test
    fun theDiagnosisReadsTheProbeFirstThenTheSelectedView() {
        assertEquals(ShellProbe.AUTO, page.diagnosisCommand())
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        backend.reply(" log ") { ran(bytes("log.out")) }
        page.start()
        waitFor { it.content is ViewContent.Status }
        assertTrue(page.diagnosisCommand()!!.contains(" status "))
        page.select(GitView.Log)
        waitFor { it.content is ViewContent.Log }
        assertTrue(page.diagnosisCommand()!!.contains(" log "))
    }

    @Test
    fun endingThePageReleasesItsOwner() {
        page.end()
        assertEquals(listOf<SshOwner>(page), line.released.toList())
        page.start()
        Thread.sleep(50)
        assertTrue(backend.sent.isEmpty())
    }

    private fun waitOn(
        model: GitPageModel,
        what: (GitPageState) -> Boolean,
    ) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!what(model.state.value)) {
            check(System.nanoTime() < until) { "timed out; state ${model.state.value}" }
            Thread.sleep(5)
        }
    }

    private fun untrackedOf(state: GitPageState) =
        (state.content as ViewContent.Status).status.entries.first { it.record == StatusRecord.Untracked }

    @Test
    fun aPageOfAProbedHostShowsItsOpenInLineAndACancelThenClosesIt() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        page.start()
        waitFor { it.content is ViewContent.Status }
        // A second page of the same host: the probe is remembered, so the path check opens the connection.
        val second = GitPageModel("p1", "~/work/other", line)
        try {
            val held = backend.hold(" rev-parse ")
            second.start()
            held.get(5, TimeUnit.SECONDS)
            waitOn(second) { (it.stage as? GitStage.Opening)?.pending?.queued == true }
            second.cancel()
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!second.closed.value) {
                check(System.nanoTime() < until) { "not closed; state ${second.state.value}" }
                Thread.sleep(5)
            }
        } finally {
            second.end()
        }
    }

    @Test
    fun aDiffOpenedWhileTheViewRunsAgainEndsTheRunAgain() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        backend.reply(" diff ") { ran(bytes("diff-untracked.out"), code = 1) }
        page.start()
        waitFor { it.content is ViewContent.Status }
        val held = backend.hold(" status ")
        page.runAgain()
        held.get(5, TimeUnit.SECONDS)
        waitFor { it.rerunning }
        page.openDiff(DiffTarget.File(untrackedOf(page.state.value)))
        waitFor { it.diff?.content is DiffContent.Loaded }
        page.closeDiff()
        assertFalse(page.state.value.rerunning)
        assertTrue(page.state.value.canRunAgain)
    }

    @Test
    fun aViewClosedForWantOfANetworkKeepsReconnectOffUntilOneIsBack() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        page.start()
        waitFor { it.content is ViewContent.Status }
        backend.reply(" status ") { OpenResult.Stopped(StopReason.NetworkLost) }
        page.onNotice(SshNotice.NetworkMissing)
        page.runAgain()
        waitFor { it.content is ViewContent.Failed }
        assertTrue(page.state.value.noNetwork)
        page.onNotice(SshNotice.CanReopen(ReopenReason.NetworkReturned))
        assertFalse(page.state.value.noNetwork)
        assertTrue(page.state.value.networkBack)
    }

    @Test
    fun aViewTheNetworkEndedKeepsRunAgainOffAsItsReconnectUntilANetworkIsBack() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        page.start()
        waitFor { it.content is ViewContent.Status }
        assertTrue(page.state.value.canRunAgain)
        backend.reply(" status ") { OpenResult.Stopped(StopReason.NetworkLost) }
        page.onNotice(SshNotice.NetworkMissing)
        page.runAgain()
        waitFor { it.content is ViewContent.Failed && !it.rerunning }
        assertFalse(page.state.value.reconnectOn)
        assertFalse(page.state.value.canRunAgain)
        page.onNotice(SshNotice.CanReopen(ReopenReason.NetworkReturned))
        assertTrue(page.state.value.reconnectOn)
        assertTrue(page.state.value.canRunAgain)

        // A view the app closed for the network, or one stopped for a changed network, the same.
        val ready = page.state.value
        val faults =
            listOf(
                GitFault.Closed(CloseReason.NetworkLost),
                GitFault.Closed(CloseReason.NetworkChanged),
                GitFault.Stopped(StopReason.NetworkChanged),
            )
        for (fault in faults) {
            val failed = ready.copy(content = ViewContent.Failed(GitFailure(fault)))
            assertFalse(failed.copy(noNetwork = true).canRunAgain)
            assertTrue(failed.canRunAgain)
        }
        // Other failures keep Run again while no network is there.
        val other = ready.copy(content = ViewContent.Failed(GitFailure(GitFault.NoStatus)), noNetwork = true)
        assertTrue(other.canRunAgain)
    }

    // A command stopped for want of a network whose failure comes after the network is back.
    private fun stoppedAfterTheNetworkCameBack(): OpenResult<ExecSource> {
        page.onNotice(SshNotice.NetworkMissing)
        page.onNotice(SshNotice.CanReopen(ReopenReason.NetworkAppeared))
        return OpenResult.Stopped(StopReason.NetworkLost)
    }

    private fun assertTheNetworkIsBack() {
        assertFalse(page.state.value.noNetwork)
        assertTrue(page.state.value.networkBack)
    }

    @Test
    fun aNetworkBackBeforeTheFailureComesIsKeptByTheFailure() {
        // The open.
        backend.reply(" rev-parse ") { stoppedAfterTheNetworkCameBack() }
        page.start()
        waitFor { it.stage is GitStage.Failed }
        assertTheNetworkIsBack()
        // A view.
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        page.restart()
        waitFor { it.content is ViewContent.Status }
        backend.reply(" status ") { stoppedAfterTheNetworkCameBack() }
        page.runAgain()
        waitFor { it.content is ViewContent.Failed }
        assertTheNetworkIsBack()
        // A diff.
        backend.reply(" status ") { ran(bytes("status.out")) }
        page.retry()
        waitFor { it.content is ViewContent.Status }
        // A result clears it.
        assertFalse(page.state.value.networkBack)
        backend.reply(" diff ") { stoppedAfterTheNetworkCameBack() }
        page.openDiff(DiffTarget.File(untrackedOf(page.state.value)))
        waitFor { it.diff?.content is DiffContent.Failed }
        assertTheNetworkIsBack()
    }

    @Test
    fun aDiffClosedInTheBackgroundRunsAgainWhenTheAppComesBack() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        page.start()
        waitFor { it.content is ViewContent.Status }
        line.foreground = false
        var first = true
        backend.reply(" diff ") { _ ->
            if (first) {
                first = false
                OpenResult.Stopped(StopReason.Background)
            } else {
                ran(bytes("diff-untracked.out"), code = 1)
            }
        }
        page.openDiff(DiffTarget.File(untrackedOf(page.state.value)))
        waitFor { it.diff?.content is DiffContent.Failed }
        line.foreground = true
        page.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        waitFor { it.diff?.content is DiffContent.Loaded }
    }

    @Test
    fun aLostSessionOfTheHostSaysOverTheViewThatThisOneMayBeLostToo() {
        aWorkTree()
        backend.reply(" status ") { ran(bytes("status.out")) }
        // Sessions lost before the page opened say nothing of its own.
        page.noteLostSessions(setOf(3uL), setOf(3uL))
        page.start()
        waitFor { it.content is ViewContent.Status }
        page.noteLostSessions(setOf(3uL), setOf(3uL))
        assertFalse(page.state.value.maybeLost)
        // Another host's session says nothing either.
        page.noteLostSessions(setOf(3uL, 5uL), setOf(3uL))
        assertFalse(page.state.value.maybeLost)
        page.noteLostSessions(setOf(3uL, 5uL, 7uL), setOf(3uL, 7uL))
        assertTrue(page.state.value.maybeLost)
        assertTrue(page.state.value.content is ViewContent.Status)
        // A run that comes back tells the connection is there.
        page.runAgain()
        waitFor { !it.rerunning && !it.maybeLost }
    }

    @Test
    fun aTypedHomePathIsReadFromTheHomeTheCommandsRunIn() {
        assertEquals(".", typedGitPath("~"))
        assertEquals("work/repo", typedGitPath("~/work/repo"))
        assertEquals(".", typedGitPath("~/"))
        assertEquals("/srv/repo", typedGitPath("/srv/repo"))
        assertEquals("C:/repo", typedGitPath("C:/repo"))
        assertEquals("~other/repo", typedGitPath("~other/repo"))
    }
}
