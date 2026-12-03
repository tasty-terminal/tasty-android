package dev.tasty.android.remote.git

import dev.tasty.android.remote.git.Fixtures.bytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The repository state and Git's refusals, from what Git wrote. */
class GitRepoJudgeTest {
    private val none = ByteArray(0)

    private fun judge(
        stdout: String,
        zero: Boolean,
        stderr: ByteArray = none,
    ) = GitRepoJudge.judge(stdout.toByteArray(), zero, stderr)

    @Test
    fun aWorkTreeGivesItsTop() {
        assertEquals(RepoState.WorkTree("/srv/work/repo"), judge("false\ntrue\n/srv/work/repo\n", zero = true))
        assertEquals(RepoState.WorkTree("C:/work/repo"), judge("false\r\ntrue\r\nC:/work/repo\r\n", zero = true))
    }

    @Test
    fun aTopWithLineBreaksOrAnEndingCarriageReturnIsKeptWhole() {
        assertEquals(RepoState.WorkTree("/srv/a\nb"), judge("false\ntrue\n/srv/a\nb\n", zero = true))
        assertEquals(RepoState.WorkTree("/srv/cr\r"), judge("false\ntrue\n/srv/cr\r\n", zero = true))
        assertEquals(RepoState.WorkTree("/srv/two\n\n"), judge("false\ntrue\n/srv/two\n\n\n", zero = true))
        val latin1 = "false\ntrue\n/srv/caf".toByteArray() + byteArrayOf(0xe9.toByte(), '\n'.code.toByte())
        val judged = GitRepoJudge.judge(latin1, true, none)
        assertEquals(RepoState.WorkTree("/srv/caf\ufffd", toplevelIsUtf8 = false), judged)
    }

    @Test
    fun aBareRepositoryOrItsGitFolderHasNoWorkTree() {
        // The top fails outside a work tree, after the first two answers (Git 2.15 ends with 0 there).
        val stderr = "fatal: this operation must be run in a work tree\n".toByteArray()
        assertEquals(RepoState.NoWorkTree(bare = true), judge("true\nfalse\n", zero = false, stderr))
        assertEquals(RepoState.NoWorkTree(bare = false), judge("false\nfalse\n", zero = false, stderr))
        assertEquals(RepoState.NoWorkTree(bare = true), judge("true\nfalse\n", zero = true))
    }

    @Test
    fun gitsRefusalsArePlacedByTheirText() {
        assertEquals(RepoState.Refused(RepoRefusal.UnsafeOwnership), judge("", zero = false, bytes("dubious.err")))
        assertEquals(RepoState.Refused(RepoRefusal.PathMissing), judge("", zero = false, bytes("missing.err")))
        val notRepository = bytes("not-a-repository.err")
        assertEquals(RepoState.Refused(RepoRefusal.NotARepository), judge("", zero = false, notRepository))
        val denied = "fatal: cannot change to '/srv/x': Permission denied\n".toByteArray()
        assertEquals(RepoState.Refused(RepoRefusal.PathDenied), judge("", zero = false, denied))
        val file = "fatal: cannot change to '/srv/x': Not a directory\n".toByteArray()
        assertEquals(RepoState.Refused(RepoRefusal.NotAFolder), judge("", zero = false, file))
        val older = "fatal: unsafe repository ('/srv/x' is owned by someone else)\n".toByteArray()
        assertEquals(RepoRefusal.UnsafeOwnership, GitRepoJudge.refusal(older))
        assertEquals(RepoRefusal.Other, GitRepoJudge.refusal("fatal: something else\n".toByteArray()))
        assertEquals(RepoState.Refused(RepoRefusal.Other), judge("true\n", zero = true))
    }

    @Test
    fun aBranchWithoutCommitsIsTold() {
        assertTrue(GitRepoJudge.noCommitsYet(bytes("log-no-commits.err")))
        assertFalse(GitRepoJudge.noCommitsYet(bytes("not-a-repository.err")))
    }

    @Test
    fun anUnknownOptionIsToldByItsTextAndExitStatus() {
        assertTrue(GitRepoJudge.unknownOption(129, bytes("worktrees-z-git2.35.err")))
        assertTrue(GitRepoJudge.unknownOption(129, bytes("no-optional-locks-git2.14.err")))
        assertFalse(GitRepoJudge.unknownOption(128, bytes("worktrees-z-git2.35.err")))
        assertFalse(GitRepoJudge.unknownOption(129, bytes("dubious.err")))
        assertTrue(GitRepoJudge.unknownOption(129, bytes("worktree-unknown-option-git2.15.err")))
    }

    @Test
    fun aRefusedNulIsToldFromOtherRefusedOptions() {
        assertTrue(GitRepoJudge.unknownNulSwitch(bytes("worktrees-z-git2.35.err")))
        assertFalse(GitRepoJudge.unknownNulSwitch(bytes("worktree-unknown-option-git2.15.err")))
        assertFalse(GitRepoJudge.unknownNulSwitch(bytes("no-optional-locks-git2.14.err")))
    }

    @Test
    fun gitsRefusalIsFoundAfterWhatTheShellWroteFirst() {
        // Windows PowerShell 5.1 through sshd writes a profile error before the command's stderr.
        val profile = bytes("ps51-profile-error.err")
        val nul = profile + bytes("worktrees-z-git2.35.err")
        assertTrue(GitRepoJudge.unknownOption(129, nul))
        assertTrue(GitRepoJudge.unknownNulSwitch(nul))
        for (other in listOf("worktree-unknown-option-git2.15.err", "no-optional-locks-git2.14.err")) {
            val refused = profile + bytes(other)
            assertTrue(other, GitRepoJudge.unknownOption(129, refused))
            assertFalse(other, GitRepoJudge.unknownNulSwitch(refused))
        }
        assertFalse(GitRepoJudge.unknownOption(129, profile))
    }

    @Test
    fun whichViewsEachStateAllows() {
        for (view in GitView.entries) {
            assertTrue(RepoState.WorkTree("/r").allows(view))
            assertFalse(RepoState.Refused(RepoRefusal.NotARepository).allows(view))
        }
        val bare = RepoState.NoWorkTree(bare = true)
        assertEquals(setOf(GitView.Log, GitView.Worktrees), GitView.entries.filter(bare::allows).toSet())
    }
}
