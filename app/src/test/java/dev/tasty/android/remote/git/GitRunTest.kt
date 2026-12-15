package dev.tasty.android.remote.git

import dev.tasty.android.net.AppStopReason
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.ExecEnd
import dev.tasty.android.net.ExecRead
import dev.tasty.android.net.NetworkEntry
import dev.tasty.android.remote.git.FakeExec.Companion.err
import dev.tasty.android.remote.git.FakeExec.Companion.exit
import dev.tasty.android.remote.git.FakeExec.Companion.out
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.ExecFailure
import uniffi.tasty_net.ExecStreamKind
import uniffi.tasty_net.ExitRecord

/** Reading a command to its end, with the display limit. */
class GitRunTest {
    @Test
    fun readsBothStreamsToTheExitAndCloses() {
        val exec = FakeExec(listOf(out("ab"), ExecRead.Waiting, err("e"), out("cd"), exit(3)))
        val run = GitRun.collect(exec, displayLimit = 100)
        assertArrayEquals("abcd".toByteArray(), run.stdout)
        assertArrayEquals("e".toByteArray(), run.stderr)
        assertEquals(ExecEnd.Exit(ExitRecord.Code(3u)), run.end)
        assertFalse(run.stdoutCut)
        assertTrue(exec.stops.isEmpty())
        assertEquals(1, exec.closes)
        assertEquals(3L, exitCode(run))
    }

    @Test
    fun pastTheDisplayLimitTheCommandIsStoppedOnceAndReadToItsEnd() {
        val exec = FakeExec(listOf(out("123456"), out("789012"), out("more"), exit(0)))
        val run = GitRun.collect(exec, displayLimit = 8)
        assertArrayEquals("12345678".toByteArray(), run.stdout)
        assertTrue(run.stdoutCut)
        assertEquals(listOf(AppStopReason.DisplayLimit), exec.stops)
        assertEquals(AppStopReason.DisplayLimit, run.appStop)
        assertEquals(1, exec.closes)
        // A cut output is a result, not a fault.
        assertNull(gitFault(run))
    }

    @Test
    fun anOutputOfExactlyTheLimitIsNotCut() {
        val exec = FakeExec(listOf(out("1234"), out("5678"), exit(0)))
        val run = GitRun.collect(exec, displayLimit = 8)
        assertFalse(run.stdoutCut)
        assertTrue(exec.stops.isEmpty())
    }

    @Test
    fun stderrPastItsLimitIsDroppedWithoutAStop() {
        val exec = FakeExec(listOf(err("abcdef"), err("gh"), exit(128)))
        val run = GitRun.collect(exec, displayLimit = 8, stderrLimit = 4)
        assertArrayEquals("abcd".toByteArray(), run.stderr)
        assertTrue(run.stderrCut)
        assertTrue(exec.stops.isEmpty())
    }

    @Test
    fun aFailureOrACloseEndsTheRead() {
        val failed = GitRun.collect(FakeExec(listOf(out("x"), ExecRead.Failed(ExecFailure.TimedOut()))), 10)
        assertTrue((failed.end as ExecEnd.Failed).failure is ExecFailure.TimedOut)
        assertArrayEquals("x".toByteArray(), failed.stdout)

        val exec = FakeExec(listOf(ExecRead.Closed(CloseReason.Background)))
        val closed = GitRun.collect(exec, 10)
        assertNull(closed.end)
        assertEquals(CloseReason.Background, closed.closed)
        assertEquals(1, exec.closes)
    }

    @Test
    fun stdoutThatOverranTheLibrarysBufferIsCutToWhatWasRead() {
        val overrun = ExecRead.Failed(ExecFailure.OutputLimitExceeded(ExecStreamKind.STDOUT))
        val run = GitRun.collect(FakeExec(listOf(out("1234"), overrun)), displayLimit = 8)
        assertArrayEquals("1234".toByteArray(), run.stdout)
        assertTrue(run.stdoutCut)
        assertNull(gitFault(run))

        // With nothing read there is nothing to show: the failure is.
        val empty = GitRun.collect(FakeExec(listOf(overrun)), displayLimit = 8)
        assertFalse(empty.stdoutCut)
        assertEquals(GitFault.Command(CommandFailure.BufferFull, stream = ExecStreamKind.STDOUT), gitFault(empty))

        // stderr that overran says nothing of stdout.
        val stderr = ExecRead.Failed(ExecFailure.OutputLimitExceeded(ExecStreamKind.STDERR))
        assertFalse(GitRun.collect(FakeExec(listOf(out("1234"), stderr)), displayLimit = 8).stdoutCut)
    }

    @Test
    fun theLibraryKeepsMoreUnreadThanAnyCommandShows() {
        for (kind in CommandKind.entries) assertTrue("$kind", NetworkEntry.EXEC_OUTPUT_BUFFER > kind.displayLimit)
    }

    @Test
    fun theHandleIsClosedWhenReadingThrows() {
        val exec = FakeExec(listOf(out("x")))
        try {
            GitRun.collect(exec, 10)
        } catch (_: IllegalStateException) {
            // The fake has no more reads.
        }
        assertEquals(1, exec.closes)
    }
}
