package dev.tasty.android.ui.remote

import dev.tasty.android.R
import dev.tasty.android.net.sshCause
import uniffi.tasty_net.SftpFailure

/**
 * The feedback of a failed SFTP call (opening the session or any call after it), or null for
 * one that shows nothing: cancelled, or a result after the app closed the session. A failure of
 * the SSH connection goes to [connectionFeedback]. Text the server sent (the end of its error
 * output, a detail) is shown as remote text.
 *
 * Only conversion lives here: the `when` lists every variant without `else`, so a variant a
 * later version adds stops the build until it is placed.
 */
fun fileFeedback(
    failure: SftpFailure,
    localNetwork: () -> FeedbackAction,
): Feedback? =
    when (failure) {
        is SftpFailure.Ssh -> {
            sshCause(failure)?.let { connectionFeedback(it, localNetwork) }
        }

        is SftpFailure.Cancelled, is SftpFailure.AlreadyClosed -> {
            null
        }

        is SftpFailure.PermissionDenied -> {
            Feedback(R.string.feedback_files_title, R.string.feedback_file_permission_denied)
        }

        is SftpFailure.NotFound -> {
            Feedback(R.string.feedback_files_title, R.string.feedback_file_not_found)
        }

        is SftpFailure.SubsystemUnavailable -> {
            Feedback(R.string.feedback_files_title, R.string.feedback_sftp_unavailable)
        }

        is SftpFailure.EndedBeforeSftp -> {
            Feedback(
                R.string.feedback_files_title,
                R.string.feedback_sftp_ended_before,
                actions = listOf(FeedbackAction.TryAgain),
                remoteText = failure.stderrTail,
            )
        }

        is SftpFailure.SessionLost -> {
            Feedback(
                R.string.feedback_files_title,
                R.string.feedback_session_lost,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        is SftpFailure.Timeout, is SftpFailure.ChannelTimeout -> {
            Feedback(
                R.string.feedback_files_title,
                R.string.feedback_file_timeout,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        is SftpFailure.Other -> {
            Feedback(
                R.string.feedback_files_title,
                R.string.feedback_file_other,
                actions = listOf(FeedbackAction.TryAgain),
                remoteText = failure.detail,
            )
        }

        is SftpFailure.UnknownSshTarget, is SftpFailure.NoSshSetup -> {
            Feedback(
                R.string.feedback_app_title,
                R.string.feedback_app_error,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }
    }
