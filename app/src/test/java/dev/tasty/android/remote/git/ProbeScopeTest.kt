package dev.tasty.android.remote.git

import dev.tasty.android.core.ProfileShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.JumpHopRecord
import uniffi.tasty_net.RefusalRecord
import uniffi.tasty_net.ResolvedTargetRecord
import uniffi.tasty_net.ResolverStateKind
import uniffi.tasty_net.SshBackendChoiceRecord
import uniffi.tasty_net.SshFailure
import uniffi.tasty_net.SshInspectionRecord
import uniffi.tasty_net.TargetInspectionRecord

/** Where a probe's result holds: its connection, its shell value, its number. */
class ProbeScopeTest {
    private val host = HostHop("box.example", 22, "me")
    private val connection = ConnectionValue(host, emptyList(), 1u)
    private val found =
        ProbeFinding(
            Probed.Known(ShellKind.Posix),
            Probed.Known(PathScheme.Posix),
            Probed.Known(true),
            GitVersion(2, 53, 0),
        )
    private val probe = ProbeResult(found, ProfileShell.AUTO, connection)

    private fun inspection(target: TargetInspectionRecord?) =
        SshInspectionRecord(
            emptyList(),
            SshBackendChoiceRecord.Refused(SshFailure.UserRequired("box")),
            null,
            ResolverStateKind.EMBEDDED,
            emptyList(),
            emptyList(),
            target,
        )

    private fun resolved(jumps: List<JumpHopRecord> = emptyList()) =
        ResolvedTargetRecord("box.example", "me", 22u, emptyList(), jumps, emptyList(), emptyList())

    @Test
    fun aConnectionValueIsTheResolvedTargetAndJumpsAtAGeneration() {
        val jump = JumpHopRecord("jump.example", 2222u, "j")
        val record = inspection(TargetInspectionRecord(resolved(listOf(jump)), emptyList(), null))
        assertEquals(
            ConnectionValue(host, listOf(HostHop("jump.example", 2222, "j")), 7u),
            ConnectionValue.of(record, 7u),
        )
    }

    @Test
    fun aReadingWithoutTargetARefusalOrNoResolutionStandsForNoConnection() {
        assertNull(ConnectionValue.of(inspection(null), 1u))
        assertNull(ConnectionValue.of(inspection(TargetInspectionRecord(null, emptyList(), null)), 1u))
        val refusal = RefusalRecord("proxy-command", "ProxyCommand", null, "refused")
        assertNull(ConnectionValue.of(inspection(TargetInspectionRecord(resolved(), emptyList(), refusal)), 1u))
    }

    @Test
    fun aShellChangeDropsTheProbeResult() {
        val memory = ProbeMemory()
        val n = memory.begin("p")
        assertTrue(memory.keep("p", n, probe, ProfileShell.AUTO, 1u))
        assertSame(probe, memory.get("p", ProfileShell.AUTO))
        assertNull(memory.get("p", ProfileShell.CMD))
        // Dropped, not only hidden: the old shell value does not bring it back.
        assertNull(memory.get("p", ProfileShell.AUTO))
    }

    @Test
    fun aProbeIsNotKeptWhenTheShellOrTheConfigChangedWhileItRan() {
        val memory = ProbeMemory()
        assertFalse(memory.keep("p", memory.begin("p"), probe, ProfileShell.POSIX, 1u))
        assertFalse(memory.keep("p", memory.begin("p"), probe, ProfileShell.AUTO, 2u))
        assertFalse(memory.keep("p", memory.begin("p"), probe, null, 1u))
        assertNull(memory.get("p", ProfileShell.AUTO))
    }

    @Test
    fun aLateProbeIsDropped() {
        val memory = ProbeMemory()
        val first = memory.begin("p")
        val second = memory.begin("p")
        assertFalse(memory.keep("p", first, probe, ProfileShell.AUTO, 1u))
        assertTrue(memory.keep("p", second, probe, ProfileShell.AUTO, 1u))
        // Another profile's probe does not make this one late.
        val other = memory.begin("q")
        val third = memory.begin("p")
        assertTrue(memory.keep("q", other, probe, ProfileShell.AUTO, 1u))
        memory.forget("p")
        assertFalse(memory.keep("p", third, probe, ProfileShell.AUTO, 1u))
        assertNull(memory.get("p", ProfileShell.AUTO))
        assertSame(probe, memory.get("q", ProfileShell.AUTO))
    }

    @Test
    fun shellResultIsDroppedWhenTheConnectionDiffers() {
        assertEquals(Availability.Available, GitUse.views(probe, connection))
        val elsewhere = connection.copy(target = HostHop("other.example", 22, "me"))
        val viaJump = connection.copy(jumps = listOf(HostHop("jump.example", 22, null)))
        val otherPort = connection.copy(target = host.copy(port = 2222))
        val otherUser = connection.copy(target = host.copy(user = null))
        val laterConfig = connection.copy(configGeneration = 2u)
        for (value in listOf(elsewhere, viaJump, otherPort, otherUser, laterConfig, null)) {
            assertEquals(value.toString(), off(UnavailableReason.TargetDiffers), GitUse.views(probe, value))
        }
    }

    @Test
    fun theViewsNeedAKnownShellGitAndASupportedVersion() {
        fun viewsWith(f: ProbeFinding) = GitUse.views(probe.copy(finding = f), connection)

        assertEquals(off(UnavailableReason.ShellUnknown), viewsWith(found.copy(shell = Probed.Unknown)))
        assertEquals(off(UnavailableReason.GitUnknown), viewsWith(found.copy(git = Probed.Unknown)))
        assertEquals(off(UnavailableReason.GitMissing), viewsWith(found.copy(git = Probed.Known(false))))
        // No `git` is told before an unknown shell.
        val noShellNoGit = found.copy(shell = Probed.Unknown, git = Probed.Known(false), version = null)
        assertEquals(off(UnavailableReason.GitMissing), viewsWith(noShellNoGit))
        val noShellGitUnknown = found.copy(shell = Probed.Unknown, git = Probed.Unknown)
        assertEquals(off(UnavailableReason.ShellUnknown), viewsWith(noShellGitUnknown))
        assertEquals(off(UnavailableReason.VersionUnknown), viewsWith(found.copy(version = null)))
        assertEquals(off(UnavailableReason.GitTooOld), viewsWith(found.copy(version = GitVersion(2, 14, 6))))
        // The path scheme is not needed for the views.
        assertEquals(Availability.Available, viewsWith(found.copy(path = Probed.Unknown)))
    }

    @Test
    fun gitPresenceIsTheProbesMarker() {
        assertEquals(Probed.Known(true), GitUse.gitPresence(probe))
        assertEquals(Probed.Unknown, GitUse.gitPresence(probe.copy(finding = found.copy(git = Probed.Unknown))))
    }

    @Test
    fun crossingToExplorerNeedsAKnownPathSchemeAndTheSameHostForSftp() {
        assertEquals(Availability.Available, GitUse.crossing(probe, connection, connection))
        val noScheme = probe.copy(finding = found.copy(path = Probed.Unknown))
        assertEquals(off(UnavailableReason.PathSchemeUnknown), GitUse.crossing(noScheme, connection, connection))
        val elsewhere = connection.copy(target = HostHop("other.example", 22, "me"))
        assertEquals(off(UnavailableReason.SftpTargetDiffers), GitUse.crossing(probe, connection, elsewhere))
        assertEquals(off(UnavailableReason.SftpTargetDiffers), GitUse.crossing(probe, connection, null))
        assertEquals(off(UnavailableReason.TargetDiffers), GitUse.crossing(probe, elsewhere, elsewhere))
    }

    @Test
    fun aFolderOpensInGitOnlyWithShellGitPathSchemeAndTheSameHosts() {
        assertEquals(Availability.Available, GitUse.folderToGit(probe, connection))
        val noShell = probe.copy(finding = found.copy(shell = Probed.Unknown))
        assertEquals(off(UnavailableReason.ShellUnknown), GitUse.folderToGit(noShell, connection))
        // No git says so even with the shell unknown: choosing a shell would not help.
        val noGit = probe.copy(finding = found.copy(shell = Probed.Unknown, git = Probed.Known(false)))
        assertEquals(off(UnavailableReason.GitMissing), GitUse.folderToGit(noGit, connection))
        val gitUnknown = probe.copy(finding = found.copy(git = Probed.Unknown))
        assertEquals(off(UnavailableReason.GitUnknown), GitUse.folderToGit(gitUnknown, connection))
        val noScheme = probe.copy(finding = found.copy(path = Probed.Unknown))
        assertEquals(off(UnavailableReason.PathSchemeUnknown), GitUse.folderToGit(noScheme, connection))
        // A jump host of its own, another user, another config generation: different hosts.
        val jumped = connection.copy(jumps = listOf(HostHop("jump.example", 22, "j")))
        assertEquals(off(UnavailableReason.SftpTargetDiffers), GitUse.folderToGit(probe, jumped))
        val user = connection.copy(target = host.copy(user = "other"))
        assertEquals(off(UnavailableReason.SftpTargetDiffers), GitUse.folderToGit(probe, user))
        val later = connection.copy(configGeneration = 2u)
        assertEquals(off(UnavailableReason.SftpTargetDiffers), GitUse.folderToGit(probe, later))
        assertEquals(off(UnavailableReason.SftpTargetDiffers), GitUse.folderToGit(probe, null))
        // The version is the Git page's to say.
        val old = probe.copy(finding = found.copy(version = GitVersion(2, 10, 0)))
        assertEquals(Availability.Available, GitUse.folderToGit(old, connection))
    }

    @Test
    fun everyViewRunsInEveryShellOnceTheViewsCan() {
        for (shell in ShellKind.entries) {
            for (view in GitView.entries) {
                assertEquals(Availability.Available, GitUse.view(Availability.Available, shell, view))
                assertEquals(
                    off(UnavailableReason.GitMissing),
                    GitUse.view(off(UnavailableReason.GitMissing), shell, view),
                )
            }
        }
    }

    private fun off(reason: UnavailableReason) = Availability.Unavailable(reason)
}
