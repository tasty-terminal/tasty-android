package dev.tasty.android.remote.git

import dev.tasty.android.core.ProfileShell
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.ExecRead
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.SshCause
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.StopReason
import dev.tasty.android.remote.git.Fixtures.bytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration

/** The flow of a Git call: probe, reading, command and output, over a fake connection. */
class RemoteGitTest {
    private val owner = SshOwner { }
    private val repo = "/srv/work/repo"
    private val here = ConnectionValue(HostHop("box.example", 22, "me"), emptyList(), 1u)
    private val oid = "645b8ae44e7941e9600e1aecae4a7c3892e05a0b"

    private class Reply(
        val matches: (String) -> Boolean,
        val result: () -> OpenResult<ExecSource>,
    )

    /** The app's side: one profile, its readings and its commands. */
    private inner class FakeBackend : GitBackend {
        var shell: ProfileShell? = ProfileShell.AUTO
        var generation: ULong = 1u
        var probeOutput: () -> OpenResult<ExecSource> = { ran(bytes("probe-auto-bash.out")) }
        var reading: (InspectUse, ULong) -> Inspected = { _, g -> Inspected.Value(here.copy(configGeneration = g)) }
        val replies = mutableListOf<Reply>()
        val sent = mutableListOf<String>()
        val read = mutableListOf<InspectUse>()

        fun reply(
            part: String,
            result: () -> OpenResult<ExecSource>,
        ) {
            replies += Reply({ part in it }, result)
        }

        override fun shellOf(profileId: String) = shell

        override fun configGeneration() = generation

        override fun inspect(
            owner: SshOwner,
            profileId: String,
            command: String,
            use: InspectUse,
            generation: ULong,
        ): Inspected {
            read += use
            assertEquals(use == InspectUse.Probe, isProbe(command))
            return reading(use, generation)
        }

        override fun exec(
            owner: SshOwner,
            profileId: String,
            command: String,
            limit: Duration,
        ): OpenResult<ExecSource> {
            sent += command
            if (isProbe(command)) {
                assertEquals(CommandKind.Probe.timeLimit, limit)
                return probeOutput()
            }
            return replies.first { it.matches(command) }.result()
        }

        val commands get() = sent.filterNot(::isProbe)
        val probes get() = sent.count(::isProbe)
    }

    private fun isProbe(command: String) =
        command in setOf(ShellProbe.AUTO, ShellProbe.POSIX, ShellProbe.POWERSHELL, ShellProbe.CMD)

    private fun ran(
        stdout: ByteArray,
        code: Int = 0,
        stderr: ByteArray = ByteArray(0),
    ): OpenResult<ExecSource> = OpenResult.Opened(FakeExec.ran(stdout, code, stderr))

    private val backend = FakeBackend()
    private val git = RemoteGit(backend, ProbeMemory())

    private fun <T> ok(outcome: GitOutcome<T>): T =
        (outcome as? GitOutcome.Ok)?.value ?: throw AssertionError("not ok: $outcome")

    private fun fault(outcome: GitOutcome<*>): GitFault =
        (outcome as? GitOutcome.Failed)?.fault ?: throw AssertionError("not failed: $outcome")

    @Test
    fun aStatusProbesReadsTheCommandAndRunsIt() {
        backend.reply(" status ") { ran(bytes("status.out")) }
        val status = ok(git.status(owner, "p", repo))
        assertEquals(6, status.entries.size)
        assertEquals(listOf(InspectUse.Probe, InspectUse.Command), backend.read)
        assertEquals(1, backend.probes)
        assertTrue(backend.commands.single().startsWith("LC_ALL=C git --no-optional-locks"))
    }

    @Test
    fun theProbeIsKeptForLaterCommandsUntilTheConfigChanges() {
        backend.reply(" status ") { ran(bytes("status.out")) }
        ok(git.status(owner, "p", repo))
        ok(git.status(owner, "p", repo))
        assertEquals(1, backend.probes)
        backend.generation = 2u
        ok(git.status(owner, "p", repo))
        assertEquals(2, backend.probes)
    }

    @Test
    fun aShellChangeProbesAgain() {
        backend.reply(" status ") { ran(bytes("status.out")) }
        ok(git.status(owner, "p", repo))
        backend.shell = ProfileShell.POSIX
        ok(git.status(owner, "p", repo))
        assertEquals(listOf(ShellProbe.AUTO, ShellProbe.POSIX), backend.sent.filter(::isProbe))
    }

    @Test
    fun gitPresenceIsReadFromTheMarkerNotTheExitCode() {
        // Found, though the probe ended with 1.
        backend.probeOutput = { ran(bytes("probe-auto-bash.out"), code = 1) }
        val found = git.probe(owner, "p") as ProbeOutcome.Ready
        assertEquals(Probed.Known(true), GitUse.gitPresence(found.result))

        // Missing, though the probe ended with 0.
        val other = FakeBackend().apply { probeOutput = { ran(bytes("probe-auto-nogit.out"), code = 0) } }
        val missing = RemoteGit(other, ProbeMemory())
        val result = (missing.probe(owner, "p") as ProbeOutcome.Ready).result
        assertEquals(Probed.Known(false), GitUse.gitPresence(result))
        assertEquals(GitFault.Unavailable(UnavailableReason.GitMissing), fault(missing.status(owner, "p", repo)))
        assertTrue(other.commands.isEmpty())
    }

    @Test
    fun noGitIsToldWhenTheShellIsNotKnown() {
        // A measured probe of a host without `git`, with its shell marker twice.
        val nogit = text(bytes("probe-auto-nogit.out"))
        backend.probeOutput = { ran((nogit + "TASTY-SHELL=cmd\n").toByteArray()) }
        val probe = (git.probe(owner, "p") as ProbeOutcome.Ready).result
        assertEquals(Probed.Unknown, probe.finding.shell)
        assertEquals(GitFault.Unavailable(UnavailableReason.GitMissing), fault(git.status(owner, "p", repo)))
        assertTrue(backend.commands.isEmpty())
    }

    @Test
    fun aGitThatIsABatchFileRunsNothing() {
        backend.probeOutput = { ran(bytes("probe-auto-ps51-sshd-gitcmd.out")) }
        assertEquals(GitFault.Unavailable(UnavailableReason.GitUnknown), fault(git.status(owner, "p", "C:/work/repo")))
        assertTrue(backend.commands.isEmpty())
    }

    @Test
    fun aCommandThatResolvesElsewhereDoesNotRun() {
        backend.reading = { use, g ->
            val target = if (use == InspectUse.Probe) here else here.copy(target = HostHop("other.example", 22, "me"))
            Inspected.Value(target.copy(configGeneration = g))
        }
        assertEquals(GitFault.Unavailable(UnavailableReason.TargetDiffers), fault(git.status(owner, "p", repo)))
        assertTrue(backend.commands.isEmpty())
    }

    @Test
    fun aConfigChangeDuringTheCommandsReadingStopsIt() {
        backend.reply(" status ") { ran(bytes("status.out")) }
        backend.reading = { use, g ->
            // The app publishes a new config while the command's reading runs.
            if (use == InspectUse.Command) backend.generation = g + 1u
            Inspected.Value(here.copy(configGeneration = g))
        }
        assertEquals(GitFault.Unavailable(UnavailableReason.TargetDiffers), fault(git.status(owner, "p", repo)))
        assertEquals(listOf(InspectUse.Probe, InspectUse.Command), backend.read)
        assertTrue(backend.commands.isEmpty())
    }

    @Test
    fun aProbeWhoseReadingStandsForNoConnectionIsNotRun() {
        backend.reading = { _, _ -> Inspected.Value(null) }
        assertEquals(
            ProbeOutcome.Failed(GitFault.Unavailable(UnavailableReason.TargetDiffers)),
            git.probe(owner, "p"),
        )
        assertEquals(0, backend.probes)
    }

    @Test
    fun aLateReadingOrALateProbeIsDropped() {
        backend.reading = { use, g ->
            if (use == InspectUse.Command) Inspected.Late else Inspected.Value(here.copy(configGeneration = g))
        }
        assertEquals(GitOutcome.Late, git.status(owner, "p", repo))
        assertTrue(backend.commands.isEmpty())

        // The config changed while the probe ran: its result is not kept.
        val other = FakeBackend()
        other.probeOutput = {
            other.generation = 5u
            ran(bytes("probe-auto-bash.out"))
        }
        assertEquals(ProbeOutcome.Late, RemoteGit(other, ProbeMemory()).probe(owner, "p"))
    }

    @Test
    fun aProbeThatCannotOpenGivesTheConnectionsFault() {
        backend.probeOutput = { OpenResult.Failed(OpenFailure.Ssh(SshCause.Cancelled)) }
        assertEquals(GitFault.Connection(SshCause.Cancelled), fault(git.status(owner, "p", repo)))
        backend.probeOutput = { OpenResult.Stopped(StopReason.Background) }
        assertEquals(GitFault.Stopped(StopReason.Background), fault(git.status(owner, "p", repo)))
        backend.shell = null
        assertEquals(GitFault.Open(OpenFailure.ProfileMissing), fault(git.status(owner, "p", repo)))
    }

    @Test
    fun anOldGitIsNotRun() {
        backend.probeOutput = { ran(bytes("probe-auto-git2.14.out")) }
        assertEquals(GitFault.Unavailable(UnavailableReason.GitTooOld), fault(git.status(owner, "p", repo)))
        assertTrue(backend.commands.isEmpty())
    }

    @Test
    fun aPathTheShellWouldChangeIsRefusedBeforeAnythingRuns() {
        backend.probeOutput = { ran(bytes("probe-auto-cmd.out")) }
        assertEquals(GitFault.Refused(Rejection.Character), fault(git.status(owner, "p", "C:/100%")))
        assertTrue(backend.commands.isEmpty())
    }

    @Test
    fun powerShellCommandsAreBuiltForIt() {
        backend.probeOutput = { ran(bytes("probe-auto-ps51-sshd.out")) }
        backend.reply(" status ") { ran(bytes("status.out")) }
        ok(git.status(owner, "p", "C:/work/repo"))
        val sent = backend.commands.single()
        assertTrue(sent, sent.startsWith("\$env:LC_ALL='C'; git "))
        assertTrue(sent, sent.contains(" -C 'C:/work/repo' "))
        assertTrue(sent, sent.endsWith("; exit \$LASTEXITCODE"))
    }

    @Test
    fun gitsRefusalsAndExitsArePlaced() {
        backend.reply(" status ") { ran(ByteArray(0), 128, bytes("dubious.err")) }
        backend.reply(" log ") { ran(ByteArray(0), 1, "error: something\n".toByteArray()) }
        assertEquals(GitFault.Repository(RepoRefusal.UnsafeOwnership), fault(git.status(owner, "p", repo)))
        assertEquals(GitFault.Exit(1), fault(git.log(owner, "p", repo)))
    }

    @Test
    fun aBranchWithoutCommitsHasAnEmptyLog() {
        backend.reply(" log ") { ran(ByteArray(0), 128, bytes("log-no-commits.err")) }
        assertEquals(GitLog(emptyList(), truncated = false), ok(git.log(owner, "p", repo)))
    }

    @Test
    fun theRepositoryStateComesWithItsRefusals() {
        backend.reply(" rev-parse ") { ran("false\ntrue\n$repo\n".toByteArray()) }
        assertEquals(RepoState.WorkTree(repo), ok(git.repository(owner, "p", repo)))
        val missing = FakeBackend().apply { reply(" rev-parse ") { ran(ByteArray(0), 128, bytes("missing.err")) } }
        assertEquals(
            RepoState.Refused(RepoRefusal.PathMissing),
            ok(RemoteGit(missing, ProbeMemory()).repository(owner, "p", "/srv/work/missing")),
        )
    }

    @Test
    fun diffsOfAFileAndOfACommit() {
        backend.reply(" diff ") { ran(bytes("diff-head.out")) }
        backend.reply(" show ") { ran(bytes("show-merge.out")) }
        val entry = StatusEntry(StatusRecord.RenamedOrCopied, 'R', '.', "renamed.txt", "old.txt")
        val top = RepoState.WorkTree(repo)
        assertEquals(4, ok(git.uncommittedDiff(owner, "p", top, entry, hasHead = true)).files.size)
        assertTrue(backend.commands.last().endsWith(" -M HEAD -- 'old.txt' 'renamed.txt'"))
        assertEquals("feat.txt", ok(git.commitDiff(owner, "p", repo, oid)).files.single().filePath)
    }

    @Test
    fun anUntrackedFileShowsAsAddedLinesThoughGitEndsWithOne() {
        backend.reply(" --no-index ") { ran(bytes("diff-untracked.out"), 1) }
        val entry = StatusEntry(StatusRecord.Untracked, '?', '?', "my file.txt")
        val diff = ok(git.uncommittedDiff(owner, "p", RepoState.WorkTree(repo), entry, hasHead = true))
        val file = diff.files.single()
        assertEquals("my file.txt", file.filePath)
        val lines = file.hunks.single().lines
        assertEquals(listOf("a", "b"), lines.map { it.content })
        assertTrue(lines.all { it.kind == DiffLineKind.Addition && it.oldLineno == null })
        // Named from the top, as Git then writes it, and shown as the status path.
        assertTrue(backend.commands.single().endsWith(" --no-index -- /dev/null './my file.txt'"))
    }

    @Test
    fun anEmptyUntrackedFileWithAQuoteAndASpaceIsShownAsTheStatusPath() {
        // Only the header comes for an empty file; its quoted halves do not read back whole.
        val header = "diff --git \"a/./a\\\" b\" \"b/./a\\\" b\"\nnew file mode 100644\nindex 0000000..e69de29\n"
        backend.reply(" --no-index ") { ran(header.toByteArray(), 1) }
        val entry = StatusEntry(StatusRecord.Untracked, '?', '?', "a\" b")
        val diff = ok(git.uncommittedDiff(owner, "p", RepoState.WorkTree(repo), entry, hasHead = true))
        val file = diff.files.single()
        assertEquals("a\" b", file.filePath)
        assertTrue(file.hunks.isEmpty())
    }

    @Test
    fun anUntrackedFileThatWentAwayIsAFailureNotAnEmptyDiff() {
        backend.reply(" --no-index ") { ran(ByteArray(0), 1, bytes("diff-untracked-gone.err")) }
        val entry = StatusEntry(StatusRecord.Untracked, '?', '?', "gone.txt")
        assertEquals(GitFault.Exit(1), fault(git.uncommittedDiff(owner, "p", RepoState.WorkTree(repo), entry, true)))
    }

    @Test
    fun exitOneIsAFailureForATrackedFile() {
        backend.reply(" diff ") { ran(bytes("diff-head.out"), 1) }
        val entry = StatusEntry(StatusRecord.Changed, '.', 'M', "a.txt")
        assertEquals(GitFault.Exit(1), fault(git.uncommittedDiff(owner, "p", RepoState.WorkTree(repo), entry, true)))
        assertTrue(backend.commands.single().endsWith(" -M HEAD -- 'a.txt'"))
    }

    @Test
    fun anUncommittedDiffRunsAtTheTopOfTheWorkTree() {
        // The status ran in a folder below the top; its paths are relative to the top.
        backend.reply(" diff ") { ran(bytes("diff-head.out")) }
        val entry = StatusEntry(StatusRecord.Changed, '.', 'M', "src/a.txt")
        ok(git.uncommittedDiff(owner, "p", RepoState.WorkTree(repo), entry, hasHead = true))
        val sent = backend.commands.single()
        assertTrue(sent, sent.contains(" -C '$repo' diff "))
        assertTrue(sent, sent.endsWith(" -M HEAD -- 'src/a.txt'"))
    }

    @Test
    fun aTopWithALineBreakIsWhereTheDiffRuns() {
        val top = "/srv/work/new\nline"
        backend.reply(" rev-parse ") { ran("false\ntrue\n$top\n".toByteArray()) }
        backend.reply(" diff ") { ran(bytes("diff-head.out")) }
        val worktree = ok(git.repository(owner, "p", "$top/src")) as RepoState.WorkTree
        assertEquals(top, worktree.toplevel)
        ok(git.uncommittedDiff(owner, "p", worktree, StatusEntry(StatusRecord.Changed, '.', 'M', "src/a.txt"), true))
        assertTrue(backend.commands.last(), backend.commands.last().contains(" -C '$top' diff "))

        // A top that is not UTF-8 is not sent.
        val sent = backend.sent.size
        val latin1 = RepoState.WorkTree("/srv/caf\ufffd", toplevelIsUtf8 = false)
        val entry = StatusEntry(StatusRecord.Changed, '.', 'M', "a.txt")
        assertEquals(GitFault.Refused(Rejection.Character), fault(git.uncommittedDiff(owner, "p", latin1, entry, true)))
        assertEquals(sent, backend.sent.size)
    }

    @Test
    fun aStatusPathThatIsNotUtf8IsNotSentToGit() {
        val output = "1 .M N... 100644 100644 100644 $oid $oid caf".toByteArray() + byteArrayOf(0xe9.toByte(), 0)
        val status = parseStatus(output, truncated = false, oldGitFsmonitorUnverified = false) as Parsed.Ok
        val diff = git.uncommittedDiff(owner, "p", RepoState.WorkTree(repo), status.value.entries.single(), true)
        assertEquals(GitFault.Refused(Rejection.Character), fault(diff))
        assertTrue(backend.sent.isEmpty())
    }

    @Test
    fun aWorktreeListFallsBackWithoutNulWhenGitDoesNotKnowIt() {
        backend.reply(" -z") { ran(ByteArray(0), 129, bytes("worktrees-z-git2.35.err")) }
        backend.reply("--porcelain") { ran(bytes("worktrees.out")) }
        val list = ok(git.worktrees(owner, "p", repo))
        assertEquals(5, list.entries.size)
        assertTrue(list.lineBreaksAmbiguous)
        assertEquals(2, backend.commands.size)
    }

    @Test
    fun aGitThatKnowsNoWorktreeListSaysSo() {
        // `-z` refused, then the list without it.
        backend.reply(" -z") { ran(ByteArray(0), 129, bytes("worktrees-z-git2.35.err")) }
        backend.reply("--porcelain") { ran(ByteArray(0), 129, bytes("worktree-unknown-option-git2.15.err")) }
        assertEquals(GitFault.WorktreesUnsupported, fault(git.worktrees(owner, "p", repo)))
        assertEquals(2, backend.commands.size)
    }

    @Test
    fun aRefusedNulIsToldBehindPowerShellsProfileError() {
        val profile = bytes("ps51-profile-error.err")
        backend.probeOutput = { ran(bytes("probe-auto-ps51-sshd.out")) }
        backend.reply(" -z;") { ran(ByteArray(0), 129, profile + bytes("worktrees-z-git2.35.err")) }
        backend.reply("--porcelain;") { ran(bytes("worktrees.out")) }
        val list = ok(git.worktrees(owner, "p", "C:/work/repo"))
        assertTrue(list.lineBreaksAmbiguous)
        assertEquals(2, backend.commands.size)

        // Another option refused behind the same profile error: not sent again.
        val other = FakeBackend()
        other.probeOutput = { ran(bytes("probe-auto-ps51-sshd.out")) }
        val refused = profile + bytes("worktree-unknown-option-git2.15.err")
        other.reply(" worktree ") { ran(ByteArray(0), 129, refused) }
        val unsupported = RemoteGit(other, ProbeMemory()).worktrees(owner, "p", "C:/work/repo")
        assertEquals(GitFault.WorktreesUnsupported, fault(unsupported))
        assertEquals(1, other.commands.size)
    }

    @Test
    fun onlyARefusedNulIsAskedAgain() {
        // Another option of the list refused, or one of the common part: not sent again.
        for (refusal in listOf("worktree-unknown-option-git2.15.err", "no-optional-locks-git2.14.err")) {
            val other = FakeBackend().apply { reply(" worktree ") { ran(ByteArray(0), 129, bytes(refusal)) } }
            val list = RemoteGit(other, ProbeMemory()).worktrees(owner, "p", repo)
            assertEquals(GitFault.WorktreesUnsupported, fault(list))
            assertEquals(refusal, 1, other.commands.size)
        }
        // A Git before 2.36 is asked without `-z` from the start; a refusal there is the same.
        val older = FakeBackend()
        val probe = text(bytes("probe-auto-bash.out")).replace("2.53.0", "2.35.8")
        older.probeOutput = { ran(probe.toByteArray()) }
        older.reply(" worktree ") { ran(ByteArray(0), 129, bytes("worktree-unknown-option-git2.15.err")) }
        assertEquals(GitFault.WorktreesUnsupported, fault(RemoteGit(older, ProbeMemory()).worktrees(owner, "p", repo)))
        assertTrue(older.commands.single().endsWith(" worktree list --porcelain"))
    }

    @Test
    fun aHandleClosedByTheAppIsTold() {
        backend.reply(" status ") { OpenResult.Opened(FakeExec(listOf(ExecRead.Closed(CloseReason.NetworkLost)))) }
        assertEquals(GitFault.Closed(CloseReason.NetworkLost), fault(git.status(owner, "p", repo)))
    }

    @Test
    fun theDiagnosisReadsTheProbeUntilOneIsKeptThenTheExactCommand() {
        val request: (GitCommands) -> CommandBuild = { it.status(repo) }
        assertEquals(ShellProbe.AUTO, git.diagnosisCommand("p", request))
        backend.reply(" status ") { ran(bytes("status.out")) }
        ok(git.status(owner, "p", repo))
        assertEquals(backend.commands.single(), git.diagnosisCommand("p", request))
    }
}
