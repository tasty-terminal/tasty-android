package dev.tasty.android.remote.git

import dev.tasty.android.core.ProfileShell
import dev.tasty.android.remote.git.Fixtures.bytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** The probe's reading of outputs measured on each shell. */
class ShellProbeTest {
    private val windowsGit = GitVersion(2, 55, 0)

    private fun finding(
        shell: ShellKind?,
        path: PathScheme?,
        git: Boolean?,
        version: GitVersion?,
    ) = ProbeFinding(
        shell?.let { Probed.Known(it) } ?: Probed.Unknown,
        path?.let { Probed.Known(it) } ?: Probed.Unknown,
        git?.let { Probed.Known(it) } ?: Probed.Unknown,
        version,
    )

    private fun auto(name: String) = ShellProbe.read(bytes(name), ShellProbe.chosen(ProfileShell.AUTO))

    @Test
    fun theAutoProbeTellsEachMeasuredShell() {
        val linux = GitVersion(2, 53, 0)
        assertEquals(finding(ShellKind.Posix, PathScheme.Posix, true, linux), auto("probe-auto-bash.out"))
        assertEquals(finding(ShellKind.Posix, PathScheme.Posix, true, linux), auto("probe-auto-dash.out"))
        assertEquals(finding(ShellKind.Posix, PathScheme.Posix, false, null), auto("probe-auto-nogit.out"))
        assertEquals(
            finding(ShellKind.PowerShell, PathScheme.Drive, true, windowsGit),
            auto("probe-auto-ps51-sshd.out"),
        )
        assertEquals(finding(ShellKind.PowerShell, PathScheme.Drive, true, windowsGit), auto("probe-auto-pwsh.out"))
        assertEquals(finding(ShellKind.Cmd, PathScheme.Drive, true, windowsGit), auto("probe-auto-cmd.out"))
        assertEquals(finding(ShellKind.Posix, PathScheme.Drive, true, windowsGit), auto("probe-auto-gitbash.out"))
    }

    @Test
    fun spacesAndCarriageReturnsAroundAMarkerAreNotPartOfIt() {
        // An earlier probe left a space before the line end on cmd.
        assertEquals(finding(ShellKind.Cmd, PathScheme.Drive, true, windowsGit), auto("probe-auto-v1-cmd.out"))
    }

    @Test
    fun aChosenShellIsTakenAndItsProbeGivesThePathAndGit() {
        val found = ShellProbe.read(bytes("probe-cmd-cmd.out"), ShellKind.Cmd)
        assertEquals(finding(ShellKind.Cmd, PathScheme.Drive, true, windowsGit), found)
    }

    @Test
    fun aGitThatIsABatchFileOnWindowsIsNotFound() {
        // A `git.cmd` or `git.bat` first on the PATH: PowerShell 5.1 through sshd, PowerShell 7 and cmd.
        val wrapper = finding(ShellKind.PowerShell, PathScheme.Drive, null, null)
        assertEquals(wrapper, auto("probe-auto-ps51-sshd-gitcmd.out"))
        assertEquals(wrapper, auto("probe-auto-pwsh-gitbat.out"))
        // cmd still prints the version, which the wrapper passes on; Git stays unknown.
        assertEquals(finding(ShellKind.Cmd, PathScheme.Drive, null, windowsGit), auto("probe-auto-cmd-gitcmd.out"))
        assertEquals(
            finding(ShellKind.Cmd, PathScheme.Drive, null, windowsGit),
            ShellProbe.read(bytes("probe-cmd-cmd-gitbat.out"), ShellKind.Cmd),
        )
        assertEquals(wrapper, ShellProbe.read(bytes("probe-ps-ps51-sshd-gitbat.out"), ShellKind.PowerShell))
        // The PowerShell probe of a profile set to PowerShell, with `git.exe`.
        assertEquals(
            finding(ShellKind.PowerShell, PathScheme.Drive, true, windowsGit),
            ShellProbe.read(bytes("probe-ps-ps51-sshd.out"), ShellKind.PowerShell),
        )
        // Git Bash runs `git.exe` itself, past a batch file on the PATH.
        assertEquals(
            finding(ShellKind.Posix, PathScheme.Drive, true, windowsGit),
            auto("probe-auto-gitbash-gitcmd.out"),
        )
    }

    @Test
    fun aProbeForAnotherShellLeavesItsItemsUnknown() {
        // The cmd probe run by Git Bash and by PowerShell 7: no marker reads as one.
        assertEquals(
            finding(ShellKind.Cmd, null, null, windowsGit),
            ShellProbe.read(bytes("probe-cmd-gitbash.out"), ShellKind.Cmd),
        )
        assertEquals(
            finding(ShellKind.Cmd, null, null, null),
            ShellProbe.read(bytes("probe-cmd-pwsh.out"), ShellKind.Cmd),
        )
    }

    @Test
    fun aRepeatedMissingOrUnknownMarkerLeavesOnlyThatItemUnknown() {
        val repeated = "TASTY-SHELL=posix\nTASTY-SHELL=posix\nTASTY-PATH=posix\nTASTY-GIT=found\ngit version 2.53.0\n"
        assertEquals(
            finding(null, PathScheme.Posix, true, GitVersion(2, 53, 0)),
            ShellProbe.read(repeated.toByteArray(), null),
        )
        val unknown = "TASTY-SHELL=fish\nTASTY-PATH=\nTASTY-GIT=maybe\n"
        assertEquals(finding(null, null, null, null), ShellProbe.read(unknown.toByteArray(), null))
        val twoVersions = "TASTY-SHELL=posix\ngit version 2.53.0\ngit version 2.40.0\n"
        assertNull(ShellProbe.read(twoVersions.toByteArray(), null).version)
        assertEquals(finding(null, null, null, null), ShellProbe.read(ByteArray(0), null))
    }

    @Test
    fun eachShellValueHasItsProbe() {
        assertEquals(ShellProbe.AUTO, ShellProbe.commandFor(ProfileShell.AUTO))
        assertEquals(ShellProbe.POSIX, ShellProbe.commandFor(ProfileShell.POSIX))
        assertEquals(ShellProbe.POWERSHELL, ShellProbe.commandFor(ProfileShell.POWER_SHELL))
        assertEquals(ShellProbe.CMD, ShellProbe.commandFor(ProfileShell.CMD))
        assertNull(ShellProbe.chosen(ProfileShell.AUTO))
        assertEquals(ShellKind.Posix, ShellProbe.chosen(ProfileShell.POSIX))
        assertEquals(ShellKind.PowerShell, ShellProbe.chosen(ProfileShell.POWER_SHELL))
        assertEquals(ShellKind.Cmd, ShellProbe.chosen(ProfileShell.CMD))
    }

    @Test
    fun theProbesUseNoDoubleQuote() {
        // The Windows command lines drop double quotes.
        for (probe in listOf(ShellProbe.AUTO, ShellProbe.POSIX, ShellProbe.POWERSHELL, ShellProbe.CMD)) {
            assertFalse(probe, probe.contains('"'))
        }
    }
}
