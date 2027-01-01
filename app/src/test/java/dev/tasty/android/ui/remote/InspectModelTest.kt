package dev.tasty.android.ui.remote

import dev.tasty.android.net.StopReason
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.InputSource
import uniffi.tasty_net.ConfigNoteRecord
import uniffi.tasty_net.RefusalRecord
import uniffi.tasty_net.ResolverStateKind
import uniffi.tasty_net.SelectedBackendReasonKind
import uniffi.tasty_net.SelectedBackendRecord
import uniffi.tasty_net.SshBackendChoiceRecord
import uniffi.tasty_net.SshBackendKindRecord
import uniffi.tasty_net.SshInspectionRecord
import uniffi.tasty_net.TargetInspectionRecord
import java.io.File
import java.time.Instant
import javax.xml.xpath.XPathFactory

/** The bands and the detail lines of the settings check. Built without the native library. */
class InspectModelTest {
    private val chosen =
        SshBackendChoiceRecord.Selected(
            SelectedBackendRecord(
                SshBackendKindRecord.EMBEDDED,
                SelectedBackendReasonKind.Configured,
                Instant.EPOCH,
                null,
            ),
        )

    private fun record(refusal: RefusalRecord?) =
        SshInspectionRecord(
            settings = emptyList(),
            backend = chosen,
            shownBackend = null,
            resolver = ResolverStateKind.EMBEDDED,
            files = emptyList(),
            fileNotes = emptyList(),
            target = TargetInspectionRecord(null, emptyList(), refusal),
        )

    @Test
    fun aCommandAPageHandsInFillsCheckACommand() {
        val command = "LC_ALL=C git -C '/srv/repo' log --format=%H -n 200"
        assertTrue(InspectModel.asksFirst(command))
        assertEquals(command, InspectModel.execInitial(command))
        // From the host page: no command, and Check a command waits to be pressed.
        assertFalse(InspectModel.asksFirst(null))
        assertEquals("", InspectModel.execInitial(null))
    }

    @Test
    fun aFileOriginReadsAsTheFileNameAndLine() {
        assertEquals("config line 12", InspectModel.originText("file:/data/app/ssh/config:12"))
        assertEquals("config", InspectModel.originText("file:/data/app/ssh/config:0"))
        assertEquals("destination", InspectModel.originText("destination"))
    }

    @Test
    fun aRefusalReadsAsWhereTheKeywordAndTheMessage() {
        val refusal = RefusalRecord("unknown_keyword", "identitesonly", "file:/x/config:12", "Bad option")
        assertEquals("config line 12\nidentitesonly\nBad option", InspectModel.refusalLines(refusal))
        assertEquals("No user", InspectModel.refusalLines(RefusalRecord("undeterminable", null, null, "No user")))
    }

    @Test
    fun theRefusalBandFollowsItsKind() {
        assertNull(InspectModel.refusalFeedback(record(null)))
        val undecided = RefusalRecord("undeterminable", null, null, "x")
        val noUser = checkNotNull(InspectModel.refusalFeedback(record(undecided)))
        assertEquals(FeedbackTone.Info, noUser.tone)
        assertEquals(words(R.string.inspect_undecided_band), noUser.body)
        val match =
            checkNotNull(
                InspectModel.refusalFeedback(record(RefusalRecord("undeterminable", "match exec", "file:/c:20", "x"))),
            )
        assertEquals(words(R.string.inspect_undecided_generic), match.body)
        val error = RefusalRecord("config_error", null, "destination", "x")
        val refused = checkNotNull(InspectModel.refusalFeedback(record(error)))
        assertEquals(FeedbackTone.Error, refused.tone)
        assertEquals(words(R.string.inspect_refused_band), refused.body)
        assertEquals(fromConfig("destination\nx"), refused.detail)
    }

    @Test
    fun aStopIsInfoWithTryAgainUnlessThePageLeft() {
        assertNull(InspectModel.stoppedFeedback(StopReason.OwnerGone))
        val stopped = checkNotNull(InspectModel.stoppedFeedback(StopReason.Background))
        assertEquals(FeedbackTone.Info, stopped.tone)
        assertEquals(words(R.string.inspect_stopped_band), stopped.title)
        assertEquals(words(R.string.conn_background_title), stopped.body)
        assertEquals(listOf(FeedbackAction.TryAgain), stopped.actions)
        assertEquals(words(R.string.inspect_stopped_passphrase), stopReasonWords(StopReason.PassphraseTimedOut))
        assertEquals(words(R.string.inspect_stopped_changed), stopReasonWords(StopReason.ProfileChanged))
        assertEquals(words(R.string.inspect_stopped_changed), stopReasonWords(StopReason.RegistrationChanged))
    }

    @Test
    fun theChangedMessageNamesBothTheHostAndItsRegistration() {
        val start = File(checkNotNull(System.getProperty("user.dir"))).absoluteFile
        val root = generateSequence(start) { it.parentFile }.first { it.resolve("settings.gradle.kts").isFile }
        val xpath = XPathFactory.newInstance().newXPath()
        val message = xpath.compile("/resources/string[@name='inspect_stopped_changed']")
        val terms =
            mapOf(
                "ja" to listOf("ホスト", "登録"),
                "ko" to listOf("호스트", "등록"),
                "b+zh+Hans" to listOf("主机", "注册"),
            )
        for ((locale, words) in terms) {
            val file = root.resolve("app/src/main/res/values-$locale/strings_remote_config.xml")
            val text = file.inputStream().use { message.evaluate(InputSource(it)) }
            for (word in words) assertTrue("$locale: $text lacks $word", word in text)
        }
    }

    @Test
    fun aNoteIsOneLine() {
        val note = ConfigNoteRecord("usekeychain", "file:/x/config:8", "/x/config", 8u, "ignored", "unknown_keyword")
        assertEquals("config line 8: usekeychain ignored (unknown_keyword)", InspectModel.noteLine(note))
    }
}
