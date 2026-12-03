package dev.tasty.android.remote.git

import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.net.AppStopReason
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.ExecEnd
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.SshCause
import dev.tasty.android.net.SshTargetException
import dev.tasty.android.net.StopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.ExecFailure
import uniffi.tasty_net.ExecStreamKind
import uniffi.tasty_net.ExitRecord
import uniffi.tasty_net.SetupFailure
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SshFailure
import java.time.Duration

/**
 * The Git branch of each failure variant, against a table with one row per variant. The tables are
 * checked to name every variant the types have, so a variant added later fails here until its row
 * is written. Built without the native library: only the Git values are compared.
 */
class GitFailureTest {
    private val userRequired = SshFailure.UserRequired("box")
    private val idle = Duration.ofSeconds(30)

    private val execCases: List<Pair<ExecFailure, GitFault?>> =
        listOf(
            ExecFailure.EmptyCommand() to GitFault.Command(CommandFailure.EmptyCommand),
            // The cause is placed by the SSH rules; only its branch is checked here.
            ExecFailure.Ssh(userRequired) to null,
            ExecFailure.OutputLimitExceeded(ExecStreamKind.STDOUT) to
                GitFault.Command(CommandFailure.BufferFull, stream = ExecStreamKind.STDOUT),
            ExecFailure.TimedOut() to GitFault.Command(CommandFailure.LibraryDeadline),
            ExecFailure.Cancelled() to GitFault.Command(CommandFailure.Cancelled),
            ExecFailure.ChannelTimeout(idle) to GitFault.Command(CommandFailure.ChannelIdle, idle = idle),
            ExecFailure.StdinClosed("closed") to GitFault.Command(CommandFailure.StdinClosed, detail = "closed"),
            ExecFailure.UnknownSshTarget("box") to GitFault.Command(CommandFailure.UnknownTarget),
            ExecFailure.NoSshSetup() to GitFault.Command(CommandFailure.NoSetup),
            ExecFailure.AlreadyClosed() to GitFault.Command(CommandFailure.AlreadyClosed),
            ExecFailure.Other("other") to GitFault.Command(CommandFailure.Other, detail = "other"),
        )

    private val exitCases: List<Pair<ExitRecord, GitFault?>> =
        listOf(
            ExitRecord.Code(128u) to GitFault.Exit(128),
            ExitRecord.Signal("KILL", false, "killed") to GitFault.Signal("KILL", false, "killed"),
            ExitRecord.Ambiguous255("tail") to GitFault.Ambiguous255("tail"),
            ExitRecord.SessionLost to GitFault.SessionLost,
            ExitRecord.NoStatus to GitFault.NoStatus,
        )

    private val openCases: List<OpenFailure> =
        listOf(
            OpenFailure.Ssh(SshCause.Cancelled),
            OpenFailure.Sftp(SftpFailure.NotFound()),
            OpenFailure.Exec(ExecFailure.NoSshSetup()),
            OpenFailure.Setup(SetupFailure.InvalidSetting("x")),
            OpenFailure.Files(SshFileException.InvalidName("x")),
            OpenFailure.Target(SshTargetException(SshTargetException.Kind.KeyMissing, "k")),
            OpenFailure.ProfileStore(SshProfileException.Io("x")),
            OpenFailure.ProfileMissing,
            OpenFailure.NoSignals,
        )

    private fun variants(type: Class<*>): Set<String> =
        type.declaredClasses
            .filter { it != type && type.isAssignableFrom(it) }
            .map { it.simpleName }
            .toSet()

    private fun checkCovers(
        type: Class<*>,
        values: List<Any>,
        count: Int,
    ) {
        val names = values.map { it.javaClass.simpleName }
        assertEquals(type.simpleName, names.size, names.toSet().size)
        assertEquals(type.simpleName, variants(type), names.toSet())
        assertEquals(type.simpleName, count, names.size)
    }

    @Test
    fun everyVariantIsPlaced() {
        checkCovers(ExecFailure::class.java, execCases.map { it.first }, 11)
        checkCovers(ExitRecord::class.java, exitCases.map { it.first }, 5)
        checkCovers(OpenFailure::class.java, openCases, 9)
    }

    @Test
    fun eachExecFailureGivesItsGitFault() {
        for ((failure, expected) in execCases) {
            val fault = gitFault(failure)
            if (expected == null) {
                assertTrue(fault is GitFault.Connection)
            } else {
                assertEquals(failure.javaClass.simpleName, expected, fault)
            }
        }
    }

    @Test
    fun eachExitGivesItsGitFaultAndZeroGivesNone() {
        for ((exit, expected) in exitCases) assertEquals(exit.javaClass.simpleName, expected, gitFault(exit))
        assertNull(gitFault(ExitRecord.Code(0u)))
    }

    @Test
    fun anOpenFailureIsSshAnExecFailureOrTheAppsBoundary() {
        for (failure in openCases) {
            val fault = gitFault(failure)
            when (failure) {
                is OpenFailure.Ssh -> assertEquals(GitFault.Connection(SshCause.Cancelled), fault)
                is OpenFailure.Exec -> assertEquals(GitFault.Command(CommandFailure.NoSetup), fault)
                else -> assertEquals(GitFault.Open(failure), fault)
            }
        }
        assertEquals(GitFault.Stopped(StopReason.Background), gitFault(StopReason.Background))
    }

    private fun run(
        end: ExecEnd?,
        appStop: AppStopReason? = null,
        closed: CloseReason? = null,
        cut: Boolean = false,
    ) = RunOutput(ByteArray(0), ByteArray(0), end, appStop, closed, cut, false)

    @Test
    fun theFaultOfARun() {
        val zero = ExecEnd.Exit(ExitRecord.Code(0u))
        val cancelled = ExecEnd.Failed(ExecFailure.Cancelled())
        assertNull(gitFault(run(zero)))
        assertEquals(GitFault.Exit(1), gitFault(run(ExecEnd.Exit(ExitRecord.Code(1u)))))
        // A cut at the display limit is a result.
        assertNull(gitFault(run(cancelled, AppStopReason.DisplayLimit, cut = true)))
        // The app's own stops are told as the app's.
        assertEquals(GitFault.AppStopped(AppStopReason.UserCancel), gitFault(run(cancelled, AppStopReason.UserCancel)))
        assertEquals(GitFault.AppStopped(AppStopReason.AppTimeout), gitFault(run(null, AppStopReason.AppTimeout)))
        // A command that ended before the app's stop keeps its own end.
        assertNull(gitFault(run(zero, AppStopReason.AppTimeout)))
        assertEquals(GitFault.Command(CommandFailure.Cancelled), gitFault(run(cancelled)))
        assertEquals(GitFault.Closed(CloseReason.NetworkLost), gitFault(run(null, closed = CloseReason.NetworkLost)))
        assertEquals(GitFault.NoStatus, gitFault(run(null)))
    }
}
