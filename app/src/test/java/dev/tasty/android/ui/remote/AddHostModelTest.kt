package dev.tasty.android.ui.remote

import dev.tasty.android.core.FileChange
import dev.tasty.android.core.SshAliasProblem
import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshHostBlock
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.ResolvedTargetRecord

/** The checks and the bands of the Add host page. Built without the native library. */
class AddHostModelTest {
    private val entry = AddEntry("build-box", "build.example.com", "dev", "2222")

    private fun resolved(
        hostname: String = "build.example.com",
        user: String? = "dev",
        port: Int = 2222,
    ) = ResolvedTargetRecord(hostname, user, port.toUShort(), emptyList(), emptyList(), emptyList(), emptyList())

    @Test
    fun anEmptyUserOrPortIsNotWritten() {
        assertEquals(
            SshHostBlock("build-box", "build.example.com", null, null),
            AddHostModel.blockOf(AddEntry("build-box", "build.example.com", "", "")),
        )
        assertEquals(SshHostBlock("build-box", "build.example.com", "dev", 2222u), AddHostModel.blockOf(entry))
    }

    @Test
    fun theAliasSaysTheFirstReasonThatApplies() {
        val taken = setOf("nas")
        assertNull(AddHostModel.aliasRefusal(null, "build-box", taken))
        assertEquals(words(R.string.add_alias_exists, "nas"), AddHostModel.aliasRefusal(null, "nas", taken))
        assertNull(AddHostModel.aliasRefusal(SshAliasProblem.EMPTY, "", taken))
        assertEquals(
            words(R.string.add_alias_too_long, 255),
            AddHostModel.aliasRefusal(SshAliasProblem.TOO_LONG, "x", taken),
        )
        assertEquals(words(R.string.add_alias_rules), AddHostModel.aliasRefusal(SshAliasProblem.CHARACTERS, "x", taken))
        assertEquals(
            words(R.string.add_alias_hash),
            AddHostModel.aliasRefusal(SshAliasProblem.READS_OTHERWISE, "#x", taken),
        )
        assertEquals(
            words(R.string.add_alias_not_destination),
            AddHostModel.aliasRefusal(SshAliasProblem.NOT_DESTINATION, "-x", taken),
        )
    }

    @Test
    fun aValueSSHConfigCannotHoldIsRefused() {
        for (value in listOf("a\u0001b", "\"x\"", "'x'", "a\\b", "build%h", "\${HOME}")) {
            assertTrue(value, AddHostModel.valueRefused(value))
        }
        for (value in listOf("", "build.example.com", "two words", "#start", "=start", "a\$b")) {
            assertFalse(value, AddHostModel.valueRefused(value))
        }
    }

    @Test
    fun thePortIsEmptyOrANumberInRange() {
        assertNull(AddHostModel.portRefusal(""))
        assertNull(AddHostModel.portRefusal("1"))
        assertNull(AddHostModel.portRefusal("65535"))
        for (port in listOf("0", "65536", "-1", "+22", "22a", "99999999999")) {
            assertEquals(port, words(R.string.add_port_range, 1, 65535), AddHostModel.portRefusal(port))
        }
    }

    @Test
    fun onlyTheValuesEnteredAreCompared() {
        assertTrue(AddHostModel.differsOf(entry, resolved()).isEmpty())
        val differs = AddHostModel.differsOf(entry, resolved("build.internal", "ci", 22))
        assertEquals(
            listOf(
                AddDiffer(R.string.add_hostname, "build.example.com", "build.internal"),
                AddDiffer(R.string.add_user, "dev", "ci"),
                AddDiffer(R.string.add_port, "2222", "22"),
            ),
            differs,
        )
        val bare = AddEntry("build-box", "build.example.com", "", "")
        assertTrue(AddHostModel.differsOf(bare, resolved(user = "ci", port = 22)).isEmpty())
    }

    @Test
    fun aPortIsComparedAsANumber() {
        val zeros = AddEntry("build-box", "build.example.com", "dev", "02222")
        assertTrue(AddHostModel.differsOf(zeros, resolved()).isEmpty())
        assertEquals(
            listOf(AddDiffer(R.string.add_port, "02222", "22")),
            AddHostModel.differsOf(zeros, resolved(port = 22)),
        )
    }

    @Test
    fun aStopNamesTheStep() {
        val conflict = AddHostModel.configStopFeedback(SshFileException.Changed("changed"))
        assertEquals(FeedbackTone.Error, conflict.tone)
        assertEquals(words(R.string.add_stopped_band, words(R.string.add_step_config)), conflict.title)
        assertEquals(words(R.string.config_conflict_band), conflict.body)
        assertFalse(conflict.closable)
        val io = AddHostModel.configStopFeedback(SshFileException.Io("no space"))
        assertEquals(words(R.string.text_lines, words(R.string.save_failed), words(R.string.fail_io)), io.body)
        val profile = AddHostModel.profileStopFeedback(failed(words(R.string.fail_io)))
        assertEquals(words(R.string.add_stopped_band, words(R.string.add_step_profile)), profile.title)
        assertEquals(
            words(R.string.text_lines, words(R.string.add_profile_failed_body), words(R.string.fail_io)),
            profile.body,
        )
    }

    @Test
    fun aFailedSyncIsAWarningNamedForItsStep() {
        assertNull(AddHostModel.syncFeedback(R.string.add_step_config, FileChange.Published))
        assertNull(AddHostModel.syncFeedback(R.string.add_step_config, FileChange.Unchanged))
        val unsynced = FileChange.PublishedUnsynced("fsync")
        val band = checkNotNull(AddHostModel.syncFeedback(R.string.add_step_config, unsynced))
        assertEquals(FeedbackTone.Warning, band.tone)
        assertEquals(words(R.string.add_step_config), band.title)
        assertEquals(words(R.string.save_sync_failed), band.body)
        assertEquals(details("fsync"), band.detail)
        assertTrue(band.closable)
    }
}
