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
        val text = LiveText.line("home", LiveText.listing("/home/$mark", 3))
        assertFalse(text.contains(mark))
        assertEquals("home length=${"/home/$mark".length} entries=3", text)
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
        assertEquals("home length=4", LiveText.clean("home", listOf("length" to 4), listOf(mark, null, "")))
        val refused =
            runCatching { LiveText.clean("home", listOf("path" to "/$mark"), listOf("host", mark)) }.exceptionOrNull()
        assertTrue(refused is IllegalStateException)
        assertFalse(refused?.message.orEmpty().contains(mark))
    }

    @Test
    fun aValueNamedLikeTheTestsOwnWordsIsNoLeak() {
        val check = LiveText.fields(LiveText.check("192.168.0.12", null, "Thread-9", looper = false, userSet = false))
        // Users named like the label, a field name or a value's part, and a one-letter user.
        for (user in listOf("user", "home", "check", "thread", "a", "e")) {
            val run = listOf("192.168.0.12", user)
            LiveText.clean("check", check, run)
            LiveText.clean("home", LiveText.listing("/srv/$mark", 1), run)
            LiveText.clean(
                "session list after the close",
                listOf(
                    "closed" to true,
                    "list" to listOf("1 CLOSED Released"),
                ),
                run,
            )
        }
    }

    @Test
    fun aValueOfTheRunInAFieldIsRefusedAsWholeWords() {
        val run = listOf("192.168.0.12", "user")
        for (value in listOf("/home/user/x", "user@192.168.0.12", "addr 192.168.0.12:22")) {
            val refused = runCatching { LiveText.clean("line", listOf("value" to value), run) }.exceptionOrNull()
            assertTrue(value, refused is IllegalStateException)
        }
        // Part of a word, or another address, is not the value.
        LiveText.clean("line", listOf("value" to "username", "addr" to "192.168.0.120"), run)
    }

    @Test
    fun aValueTheServerSentIsRefusedAnywhereInTheLine() {
        val home = "/srv/$mark/home"
        // Written into the label by the caller, not given as a field.
        val inLabel =
            runCatching {
                LiveText.clean(
                    "home $home",
                    emptyList(),
                    emptyList(),
                    listOf(home),
                )
            }.exceptionOrNull()
        assertTrue(inLabel is IllegalStateException)
        val inField =
            runCatching {
                LiveText.clean("home", listOf("path" to home), emptyList(), listOf(home))
            }.exceptionOrNull()
        assertTrue(inField is IllegalStateException)
        // A short value the server sent is looked for as whole words of the fields only.
        LiveText.clean("home", LiveText.listing(home, 1), emptyList(), listOf("a", "home"))
    }
}
