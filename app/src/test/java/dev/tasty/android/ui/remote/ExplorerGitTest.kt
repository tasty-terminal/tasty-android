package dev.tasty.android.ui.remote

import dev.tasty.android.core.ProfileShell
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.remote.git.ConnectionValue
import dev.tasty.android.remote.git.GitFault
import dev.tasty.android.remote.git.GitVersion
import dev.tasty.android.remote.git.HostHop
import dev.tasty.android.remote.git.PathScheme
import dev.tasty.android.remote.git.ProbeFinding
import dev.tasty.android.remote.git.ProbeOutcome
import dev.tasty.android.remote.git.ProbeResult
import dev.tasty.android.remote.git.Probed
import dev.tasty.android.remote.git.ShellKind
import dev.tasty.android.remote.git.UnavailableReason
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Test

/** What Explorer's Git row says for each probe outcome. */
class ExplorerGitTest {
    private val connection = ConnectionValue(HostHop("box.example", 22, "me"), emptyList(), 1u)
    private val found =
        ProbeFinding(
            Probed.Known(ShellKind.Posix),
            Probed.Known(PathScheme.Posix),
            Probed.Known(true),
            GitVersion(2, 53, 0),
        )

    private fun ready(finding: ProbeFinding = found) =
        ProbeOutcome.Ready(ProbeResult(finding, ProfileShell.AUTO, connection))

    @Test
    fun aProbeThatFoundEverythingOpensWhenSftpReachesTheSameHosts() {
        assertEquals(FolderGit.On, FolderGit.of(ready()) { connection })
        val elsewhere = connection.copy(target = HostHop("other.example", 22, "me"))
        assertEquals(FolderGit.Off(UnavailableReason.SftpTargetDiffers), FolderGit.of(ready()) { elsewhere })
    }

    @Test
    fun eachMissingConditionIsItsOwnReason() {
        val noShell = found.copy(shell = Probed.Unknown)
        assertEquals(FolderGit.Off(UnavailableReason.ShellUnknown), FolderGit.of(ready(noShell)) { connection })
        val noGit = found.copy(git = Probed.Known(false))
        assertEquals(FolderGit.Off(UnavailableReason.GitMissing), FolderGit.of(ready(noGit)) { connection })
        val noScheme = found.copy(path = Probed.Unknown)
        assertEquals(FolderGit.Off(UnavailableReason.PathSchemeUnknown), FolderGit.of(ready(noScheme)) { connection })
    }

    @Test
    fun aProbeWhoseReadingCouldNotStandIsOffAndOneThatDidNotRunTellsNothing() {
        val target = ProbeOutcome.Failed(GitFault.Unavailable(UnavailableReason.TargetDiffers))
        assertEquals(FolderGit.Off(UnavailableReason.TargetDiffers), FolderGit.of(target) { error("not read") })
        val open = ProbeOutcome.Failed(GitFault.Open(OpenFailure.ProfileMissing))
        assertEquals(FolderGit.NotChecked, FolderGit.of(open) { error("not read") })
        assertEquals(FolderGit.NotChecked, FolderGit.of(ProbeOutcome.Late) { error("not read") })
    }

    @Test
    fun eachReasonHasTheWordsOfTheDesign() {
        assertEquals(R.string.cross_shell_unknown, folderGitReason(UnavailableReason.ShellUnknown))
        // A command that could not be matched to a destination: the Git page asks for the shell then.
        assertEquals(R.string.cross_shell_unknown, folderGitReason(UnavailableReason.TargetDiffers))
        assertEquals(R.string.cross_no_git, folderGitReason(UnavailableReason.GitMissing))
        assertEquals(R.string.cross_path_style_unknown, folderGitReason(UnavailableReason.PathSchemeUnknown))
        assertEquals(R.string.cross_target_differs, folderGitReason(UnavailableReason.SftpTargetDiffers))
        assertEquals(R.string.cross_not_checked, folderGitReason(UnavailableReason.GitUnknown))
    }
}
