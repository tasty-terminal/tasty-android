package dev.tasty.android.ui.remote

import dev.tasty.android.core.SshProfileException
import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.KeyNameBusyException
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.ProfileSave
import dev.tasty.android.net.SshNotice
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uniffi.tasty_net.SftpFailure
import java.io.IOException

/** The bands of the host page: its problems, its saves and deletes, and its connection check. */
class HostPageTest {
    private val place = FeedbackPlace("box", 10) { FeedbackAction.RequestPermission }

    @Test
    fun eachProblemSaysWhatToDo() {
        assertEquals(
            Feedback(
                FeedbackTone.Warning,
                words(R.string.problem_alias_short),
                words(R.string.problem_alias_long),
                actions = listOf(FeedbackAction.EditConfig),
            ),
            problemFeedback(HostProblem.NotDestination),
        )
        assertEquals(
            Feedback(FeedbackTone.Warning, words(R.string.problem_keys_short), words(R.string.problem_keys_long)),
            problemFeedback(HostProblem.TooManyKeys),
        )
        assertEquals(
            Feedback(
                FeedbackTone.Warning,
                words(R.string.problem_missing_key_short),
                words(R.string.problem_missing_key_long, "old"),
            ),
            problemFeedback(HostProblem.MissingKey("old")),
        )
    }

    @Test
    fun aSaveEndsInOneOfItsBands() {
        val done = HostPageModel.savedFeedback()
        assertEquals(
            Feedback(FeedbackTone.Success, body = words(R.string.save_done), closable = true),
            HostPageModel.saveFeedback(ProfileSave.Published, done),
        )
        assertEquals(
            Feedback(
                FeedbackTone.Warning,
                body = words(R.string.save_sync_failed),
                detail = details("fsync failed"),
                closable = true,
            ),
            HostPageModel.saveFeedback(ProfileSave.PublishedSyncFailed(IOException("fsync failed")), done),
        )
        val notSaved =
            HostPageModel.saveFeedback(ProfileSave.NotPublished(SshProfileException.Invalid("alias used")), done)
        assertEquals(FeedbackTone.Error, notSaved.tone)
        assertEquals(words(R.string.save_failed), notSaved.title)
        assertEquals(words(R.string.fail_profile_invalid), notSaved.body)
        assertEquals(details("alias used"), notSaved.detail)
        assertEquals(true, notSaved.closable)
    }

    @Test
    fun aRenameSaysTheConfigKeepsTheOldHostLine() {
        assertEquals(
            Feedback(
                FeedbackTone.Info,
                body = words(R.string.host_renamed_band, "old"),
                actions = listOf(FeedbackAction.EditConfig),
                closable = true,
            ),
            HostPageModel.saveFeedback(ProfileSave.Published, HostPageModel.renamedFeedback("old")),
        )
    }

    @Test
    fun aSaveFailureIsPlacedByItsKind() {
        assertEquals(
            words(R.string.key_blocked_deleting_band, "work"),
            HostPageModel.saveFailureFeedback(KeyNameBusyException("work")).title,
        )
        assertEquals(
            failed(words(R.string.fail_profile_store), detail = details("IllegalStateException")),
            HostPageModel.saveFailureFeedback(IllegalStateException("not shown")),
        )
    }

    @Test
    fun aDeleteEndsInOneOfItsBands() {
        assertEquals(
            Feedback(FeedbackTone.Success, body = words(R.string.host_deleted_band, "box"), closable = true),
            HostPageModel.deleteFeedback(ProfileSave.Published, "box"),
        )
        assertNull(HostPageModel.deleteFeedback(ProfileSave.Unchanged, "box"))
        assertEquals(
            words(R.string.save_sync_failed),
            HostPageModel.deleteFeedback(ProfileSave.PublishedSyncFailed(IOException("x")), "box")?.body,
        )
        val failed = HostPageModel.deleteFeedback(ProfileSave.NotPublished(SshProfileException.Io("disk full")), "box")
        assertEquals(words(R.string.host_delete_failed_band), failed?.title)
        assertEquals(words(R.string.fail_io), failed?.body)
        assertEquals(details("disk full"), failed?.detail)
    }

    @Test
    fun aCheckInLineNamesTheScreenAhead() {
        val owner =
            object : ScreenOwner {
                override val kind = OwnerKind.Explorer

                override fun onNotice(notice: SshNotice) = Unit
            }
        assertEquals(
            Feedback(
                FeedbackTone.Info,
                body = words(R.string.conn_queued_body, words(R.string.conn_owner_explorer), "nas"),
                actions = listOf(FeedbackAction.CancelOther),
            ),
            queuedFeedback(AttemptInfo(3, owner, "p2"), mapOf("p2" to "nas")),
        )
        // An owner that is not a screen's, or a host no longer listed: the title alone.
        val bare =
            Feedback(
                FeedbackTone.Info,
                title = words(R.string.conn_queued_title),
                actions = listOf(FeedbackAction.CancelOther),
            )
        assertEquals(bare, queuedFeedback(AttemptInfo(3, {}, "p2"), mapOf("p2" to "nas")))
        assertEquals(bare, queuedFeedback(AttemptInfo(3, owner, "p9"), mapOf("p2" to "nas")))
    }

    @Test
    fun theCheckBandsHaveTheDesignsWordsAndButtons() {
        val reconnect = listOf(FeedbackAction.Reconnect)
        assertEquals(
            Feedback(FeedbackTone.Info, words(R.string.conn_reopenable_title), words(R.string.conn_background_body)),
            checkFeedback(CheckBand.Background, place),
        )
        assertEquals(
            Feedback(FeedbackTone.Warning, words(R.string.conn_no_network_title), words(R.string.conn_no_network_wait)),
            checkFeedback(CheckBand.NoNetworkWaiting, place),
        )
        assertEquals(
            Feedback(
                FeedbackTone.Warning,
                words(R.string.conn_no_network_title),
                words(R.string.conn_no_network_closed),
                actions = reconnect,
            ),
            checkFeedback(CheckBand.NoNetwork(back = false), place),
        )
        assertEquals(
            Feedback(
                FeedbackTone.Info,
                words(R.string.conn_reopenable_title),
                words(R.string.conn_network_back_body),
                actions = reconnect,
            ),
            checkFeedback(CheckBand.NoNetwork(back = true), place),
        )
        assertEquals(
            Feedback(FeedbackTone.Warning, words(R.string.conn_network_changed_title), actions = reconnect),
            checkFeedback(CheckBand.NetworkChanged, place),
        )
        assertEquals(
            failed(words(R.string.file_permission_denied)),
            checkFeedback(CheckBand.Failure(OpenFailure.Sftp(SftpFailure.PermissionDenied())), place),
        )
        assertNull(checkFeedback(CheckBand.Failure(OpenFailure.Sftp(SftpFailure.Cancelled())), place))
    }
}
