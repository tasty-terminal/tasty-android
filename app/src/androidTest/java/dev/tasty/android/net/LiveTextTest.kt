package dev.tasty.android.net

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.ExecFailure
import uniffi.tasty_net.SetupFailure
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SshFailure
import java.time.Duration

/** The live tests' log text keeps out what the run and the server gave; no server is needed. */
@RunWith(AndroidJUnit4::class)
class LiveTextTest {
    private val mark = "live-text-mark-5e1d"

    @Test
    fun aFailureOrAResultCarriesNoTextTheServerSent() {
        val failure = SftpFailure.EndedBeforeSftp(null, mark)
        // The failure itself carries it.
        assertTrue(failure.message.orEmpty().contains(mark))
        assertFalse(LiveText.describe(OpenResult.Failed(OpenFailure.Sftp(failure))).contains(mark))
        assertFalse(LiveText.kind(SftpResult.Failed(failure)).contains(mark))
        assertFalse(LiveText.kind(SftpResult.Ok(mark)).contains(mark))
    }

    @Test
    fun aCheckCarriesNoValueOfTheRun() {
        val check = LiveText.check(mark, mark, "worker", looper = false, userSet = true)
        assertFalse(check.toString().contains(mark))
    }

    @Test
    fun aListingOfTheHomeCarriesNoPath() {
        val text = LiveText.listing("/home/$mark", 3)
        assertFalse(text.contains(mark))
        assertTrue(text.contains("3 entries"))
    }

    @Test
    fun aFailureOfEveryBranchCarriesNoTextItHolds() {
        val timedOut = SshFailure.TimedOut(mark, Duration.ofSeconds(1))
        val failures =
            listOf(
                OpenFailure.Setup(SetupFailure.InvalidSetting(mark)),
                OpenFailure.Exec(ExecFailure.Ssh(timedOut)),
                OpenFailure.Ssh(sshCause(timedOut)),
                OpenFailure.Sftp(SftpFailure.EndedBeforeSftp(null, mark)),
            )
        for (failure in failures) {
            val text = LiveText.describe(OpenResult.Failed(failure))
            assertFalse(text, text.contains(mark))
        }
    }

    @Test
    fun aTextWithAValueOfTheRunIsRefused() {
        assertEquals("home length 4", LiveText.clean("home length 4", listOf(mark, null, "")))
        val refused = runCatching { LiveText.clean("home /$mark", listOf("host", mark)) }.exceptionOrNull()
        assertTrue(refused is IllegalStateException)
        assertFalse(refused?.message.orEmpty().contains(mark))
    }
}
