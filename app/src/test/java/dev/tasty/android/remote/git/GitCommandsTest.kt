package dev.tasty.android.remote.git

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The command texts, the version table and the path conversions. */
class GitCommandsTest {
    private val current = GitVersion(2, 53, 0)
    private val common = "--no-optional-locks -c core.quotepath=false -c core.fsmonitor=false --literal-pathspecs"

    // Fixed prefixes: what the parser reads whatever diff.mnemonicPrefix or diff.noprefix says.
    private val diffFlags = "--no-color --no-ext-diff --no-textconv --src-prefix=a/ --dst-prefix=b/"
    private val oid = "645b8ae44e7941e9600e1aecae4a7c3892e05a0b"

    private fun text(build: CommandBuild): String = (build as CommandBuild.Ok).command.text

    @Test
    fun versionLinesAreRead() {
        assertEquals(GitVersion(2, 14, 6), GitVersion.parse("git version 2.14.6"))
        assertEquals(GitVersion(2, 55, 0), GitVersion.parse("git version 2.55.0.windows.2"))
        assertEquals(GitVersion(2, 39, 5), GitVersion.parse("git version 2.39.5 (Apple Git-154)"))
        assertEquals(GitVersion(2, 53, 0), GitVersion.parse("git version 2.53"))
        assertEquals(GitVersion(2, 53, 0), GitVersion.parse("  git version 2.53.0\r"))
        assertNull(GitVersion.parse("git version"))
        assertNull(GitVersion.parse("TASTY-GIT=found"))
        assertNull(GitVersion.parse("git version x.y"))
    }

    @Test
    fun theVersionTable() {
        val old = GitVersion.parse("git version 2.14.6")!!
        val first = GitVersion.parse("git version 2.15.4")!!
        val before = GitVersion.parse("git version 2.35.8")!!
        val from = GitVersion.parse("git version 2.36.0")!!
        val windows = GitVersion.parse("git version 2.55.0.windows.2")!!
        assertFalse(old.supported)
        assertTrue(first.supported)
        assertFalse(first.booleanFsmonitor)
        assertFalse(before.booleanFsmonitor)
        assertFalse(before.worktreeNul)
        assertTrue(from.booleanFsmonitor)
        assertTrue(from.worktreeNul)
        assertTrue(windows.supported && windows.worktreeNul)
    }

    @Test
    fun posixCommandTexts() {
        val c = GitCommands(ShellKind.Posix, PathScheme.Posix, current)
        val repo = "/srv/work/repo"
        assertEquals(
            "LC_ALL=C git $common -C '$repo' rev-parse --is-bare-repository --is-inside-work-tree --show-toplevel",
            text(c.repository(repo)),
        )
        assertEquals(
            "LC_ALL=C git $common -C '$repo' status --porcelain=v2 -z --branch --untracked-files=all",
            text(c.status(repo)),
        )
        assertEquals(
            "LC_ALL=C git $common -C '$repo' log -z --pretty=raw --decorate=short --no-show-signature --no-color " +
                "--no-ext-diff --no-textconv --max-count=1000",
            text(c.log(repo)),
        )
        assertEquals(
            "LC_ALL=C git $common -C '$repo' diff $diffFlags -M HEAD -- 'old.txt' 'new.txt'",
            text(c.uncommittedDiff(repo, "new.txt", "old.txt", hasHead = true)),
        )
        assertEquals(
            "LC_ALL=C git $common -C '$repo' diff $diffFlags -M --cached -- 'a.txt'",
            text(c.uncommittedDiff(repo, "a.txt", null, hasHead = false)),
        )
        assertEquals(
            "LC_ALL=C git $common -C '$repo' show --format= $diffFlags -M -m " +
                "--first-parent $oid --",
            text(c.commitDiff(repo, oid)),
        )
        assertEquals("LC_ALL=C git $common -C '$repo' worktree list --porcelain -z", text(c.worktrees(repo)))
        assertEquals("LC_ALL=C git $common -C '$repo' worktree list --porcelain", text(c.worktrees(repo, nul = false)))
    }

    @Test
    fun anOlderGitGetsTheEmptyFsmonitorValueAndNoNulWorktreeList() {
        val c = GitCommands(ShellKind.Posix, null, GitVersion(2, 35, 8))
        assertTrue(text(c.status("/r")).contains(" -c core.fsmonitor= --literal-pathspecs "))
        assertTrue(text(c.worktrees("/r")).endsWith("worktree list --porcelain"))
    }

    @Test
    fun windowsShellCommandTexts() {
        val repo = "C:/work/repo"
        val ps = GitCommands(ShellKind.PowerShell, PathScheme.Drive, current)
        assertEquals(
            "\$env:LC_ALL='C'; git $common -C '$repo' status --porcelain=v2 -z --branch --untracked-files=all; " +
                "exit \$LASTEXITCODE",
            text(ps.status(repo)),
        )
        val cmd = GitCommands(ShellKind.Cmd, PathScheme.Drive, current)
        assertEquals(
            "set LC_ALL=C&& git $common -C \"$repo\" status --porcelain=v2 -z --branch --untracked-files=all",
            text(cmd.status(repo)),
        )
        assertEquals(CommandBuild.Refused(Rejection.Character), cmd.status("C:/100%"))
    }

    @Test
    fun anUntrackedFileIsComparedWithNothingInEveryShell() {
        val file = "notes/remote todo.txt"
        val tail = "diff $diffFlags --no-index -- /dev/null"
        assertEquals(
            "LC_ALL=C git $common -C '/srv/r' $tail './$file'",
            text(GitCommands(ShellKind.Posix, PathScheme.Posix, current).untrackedDiff("/srv/r", file)),
        )
        assertEquals(
            "\$env:LC_ALL='C'; git $common -C 'C:/r' $tail './$file'; exit \$LASTEXITCODE",
            text(GitCommands(ShellKind.PowerShell, PathScheme.Drive, current).untrackedDiff("C:/r", file)),
        )
        val cmd = GitCommands(ShellKind.Cmd, PathScheme.Drive, current)
        assertEquals("set LC_ALL=C&& git $common -C \"C:/r\" $tail \"./$file\"", text(cmd.untrackedDiff("C:/r", file)))
        assertEquals(CommandBuild.Refused(Rejection.Character), cmd.untrackedDiff("C:/r", "100%.txt"))
    }

    @Test
    fun anUntrackedFileNamedWithADashIsNamedFromTheTop() {
        // A lone `-` after `--no-index` is standard input; `./-` is the file.
        val tail = "diff $diffFlags --no-index -- /dev/null"
        val posix = GitCommands(ShellKind.Posix, PathScheme.Posix, current)
        val power = GitCommands(ShellKind.PowerShell, PathScheme.Drive, current)
        val cmd = GitCommands(ShellKind.Cmd, PathScheme.Drive, current)
        for (file in listOf("-", "-x", "--y", "dir/-")) {
            assertEquals(
                "LC_ALL=C git $common -C '/srv/r' $tail './$file'",
                text(posix.untrackedDiff("/srv/r", file)),
            )
            assertEquals(
                "\$env:LC_ALL='C'; git $common -C 'C:/r' $tail './$file'; exit \$LASTEXITCODE",
                text(power.untrackedDiff("C:/r", file)),
            )
            assertEquals(
                "set LC_ALL=C&& git $common -C \"C:/r\" $tail \"./$file\"",
                text(cmd.untrackedDiff("C:/r", file)),
            )
        }
        // A path that already starts from the top or from a root is given as it is.
        assertEquals("LC_ALL=C git $common -C '/srv/r' $tail './a'", text(posix.untrackedDiff("/srv/r", "./a")))
        val rooted = posix.untrackedDiff("/srv/r", "/srv/r/a")
        assertEquals("LC_ALL=C git $common -C '/srv/r' $tail '/srv/r/a'", text(rooted))
    }

    @Test
    fun aCommitDiffTakesOnlyAFullObjectId() {
        val c = GitCommands(ShellKind.Posix, null, current)
        assertEquals(CommandBuild.Refused(Rejection.Character), c.commitDiff("/r", "HEAD"))
        assertEquals(CommandBuild.Refused(Rejection.Character), c.commitDiff("/r", "--output=/x"))
        assertEquals(CommandBuild.Refused(Rejection.Character), c.commitDiff("/r", oid.take(7)))
    }

    @Test
    fun eachCommandHasItsKindsLimits() {
        val c = GitCommands(ShellKind.Posix, null, current)
        assertEquals(CommandKind.Repository, (c.repository("/r") as CommandBuild.Ok).command.kind)
        assertEquals(CommandKind.Status, (c.status("/r") as CommandBuild.Ok).command.kind)
        assertEquals(CommandKind.Log, (c.log("/r") as CommandBuild.Ok).command.kind)
        assertEquals(CommandKind.Diff, (c.commitDiff("/r", oid) as CommandBuild.Ok).command.kind)
        assertEquals(CommandKind.Worktrees, (c.worktrees("/r") as CommandBuild.Ok).command.kind)
        for (kind in CommandKind.entries) {
            assertTrue(kind.name, kind.displayLimit > 0 && !kind.timeLimit.isNegative && !kind.timeLimit.isZero)
        }
    }

    @Test
    fun pathConversionOnlyForAConfirmedDriveScheme() {
        assertEquals("C:/Users/x", gitPathOf("/C:/Users/x", PathScheme.Drive))
        assertEquals("C:", gitPathOf("/C:", PathScheme.Drive))
        // A path's form never decides the scheme.
        assertEquals("/C:/Users/x", gitPathOf("/C:/Users/x", null))
        assertEquals("/C:/Users/x", gitPathOf("/C:/Users/x", PathScheme.Posix))
        assertEquals("/home/x", gitPathOf("/home/x", PathScheme.Drive))

        assertEquals("/C:/Users/x", sftpPathOf("C:/Users/x", PathScheme.Drive, utf8 = true))
        assertNull(sftpPathOf("C:/Users/x", null, utf8 = true))
        assertNull(sftpPathOf("/home/x", null, utf8 = true))
        assertNull(sftpPathOf("/home/x", PathScheme.Drive, utf8 = true))
        assertEquals("/home/x", sftpPathOf("/home/x", PathScheme.Posix, utf8 = true))
        assertNull(sftpPathOf("C:/x", PathScheme.Posix, utf8 = true))
        assertNull(sftpPathOf("/home/x", PathScheme.Posix, utf8 = false))
    }
}
