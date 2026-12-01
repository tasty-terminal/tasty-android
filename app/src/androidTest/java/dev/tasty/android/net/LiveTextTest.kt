package dev.tasty.android.net

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.SftpFailure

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
}
