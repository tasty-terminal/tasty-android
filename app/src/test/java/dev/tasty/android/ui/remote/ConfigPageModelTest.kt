package dev.tasty.android.ui.remote

import dev.tasty.android.core.FileChange
import dev.tasty.android.core.SshAliasProblem
import dev.tasty.android.core.SshConfigHostBlock
import dev.tasty.android.core.SshFileException
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** The words of the SSH config page: the blocks it lists and the bands of a save. Built without the native library. */
class ConfigPageModelTest {
    private fun block(
        alias: String,
        count: UInt = 1u,
        problem: SshAliasProblem? = null,
    ) = SshConfigHostBlock(alias, count, problem)

    @Test
    fun aBlockSaysWhyItCannotBecomeAHost() {
        val have = setOf("build-box")
        assertNull(ConfigPageModel.block(block("nas"), have).refusal)
        assertEquals(R.string.config_host_added_already, ConfigPageModel.block(block("build-box"), have).refusal)
        assertEquals(R.string.config_host_same_alias, ConfigPageModel.block(block("lab", 2u), have).refusal)
        assertEquals(
            R.string.config_host_not_destination,
            ConfigPageModel.block(block("-oProxyCommand", problem = SshAliasProblem.NOT_DESTINATION), have).refusal,
        )
        for (problem in SshAliasProblem.entries - SshAliasProblem.NOT_DESTINATION) {
            val refused = ConfigPageModel.block(block("x", problem = problem), have)
            assertEquals(R.string.config_host_bad_alias, refused.refusal)
        }
    }

    @Test
    fun aHostAlreadyThereComesBeforeTheOtherReasons() {
        val refused = ConfigPageModel.block(block("lab", 2u, SshAliasProblem.CHARACTERS), setOf("lab"))
        assertEquals(R.string.config_host_added_already, refused.refusal)
    }

    @Test
    fun aSaveSaysWhatItWrote() {
        assertEquals(
            Feedback(FeedbackTone.Success, body = words(R.string.config_saved_band), closable = true),
            ConfigPageModel.savedFeedback(FileChange.Published),
        )
        assertEquals(
            Feedback(
                FeedbackTone.Warning,
                body = words(R.string.save_sync_failed),
                detail = details("fsync failed"),
                closable = true,
            ),
            ConfigPageModel.savedFeedback(FileChange.PublishedUnsynced("fsync failed")),
        )
        assertNull(ConfigPageModel.savedFeedback(FileChange.Unchanged))
    }

    @Test
    fun aConflictOffersReloadAndStays() {
        val conflict = ConfigPageModel.saveFailedFeedback(SshFileException.Changed("changed"))
        assertEquals(words(R.string.config_conflict_band), conflict.title)
        assertEquals(listOf(FeedbackAction.Reload), conflict.actions)
        assertFalse(conflict.closable)
        val failed = ConfigPageModel.saveFailedFeedback(SshFileException.Io("no space"))
        assertEquals(words(R.string.save_failed), failed.title)
        assertEquals(words(R.string.fail_io), failed.body)
    }
}
