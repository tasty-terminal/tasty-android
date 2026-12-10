package dev.tasty.android.ui.remote

import dev.tasty.android.net.sshCause
import io.github.tasty_terminal.tasty.R
import uniffi.tasty_net.ExitRecord
import uniffi.tasty_net.SftpFailure

/**
 * The feedback of a failed SFTP call (opening the session or any call after it), or null for
 * one that shows nothing: cancelled, or a result after the app closed the session. A failure of
 * the SSH connection goes to [connectionFeedback]. Text the server sent (the end of its error
 * output, a message with a code) is shown as sent by the remote; a local reason under Details.
 *
 * Only conversion lives here: the `when` lists every variant without `else`, so a variant a
 * later version adds stops the build until it is placed.
 */
fun fileFeedback(
    failure: SftpFailure,
    place: FeedbackPlace,
): Feedback? =
    when (failure) {
        is SftpFailure.Ssh -> {
            sshCause(failure)?.let { connectionFeedback(it, place) }
        }

        is SftpFailure.Cancelled, is SftpFailure.AlreadyClosed -> {
            null
        }

        is SftpFailure.PermissionDenied -> {
            failed(words(R.string.file_permission_denied))
        }

        is SftpFailure.NotFound -> {
            failed(words(R.string.file_not_found))
        }

        // No reason is claimed: the server gave none.
        is SftpFailure.SubsystemUnavailable -> {
            failed(words(R.string.file_subsystem), words(R.string.file_subsystem_body))
        }

        is SftpFailure.EndedBeforeSftp -> {
            failed(
                words(R.string.file_ended),
                failure.sshExit?.let(::exitValue)?.let { words(R.string.file_ended_body, it) },
                fromRemote(failure.stderrTail),
            )
        }

        is SftpFailure.SessionLost, is SftpFailure.ChannelTimeout -> {
            failed(words(R.string.file_lost), actions = listOf(FeedbackAction.Reconnect))
        }

        is SftpFailure.Timeout -> {
            failed(
                words(R.string.file_timeout, place.sftpTimeoutSeconds),
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        // With a code the server answered, and its message is its own. Without one the reason is
        // local, and it does not say the connection was lost.
        is SftpFailure.Other -> {
            val code = failure.code
            if (code != null) {
                failed(words(R.string.file_other, code.toString()), detail = fromRemote(failure.detail))
            } else {
                failed(
                    words(R.string.file_other_no_code),
                    detail = details(failure.detail),
                    actions = listOf(FeedbackAction.Reconnect),
                )
            }
        }

        is SftpFailure.UnknownSshTarget -> {
            failed(words(R.string.file_unknown_target))
        }

        is SftpFailure.NoSshSetup -> {
            failed(words(R.string.file_no_setup))
        }
    }

/** The exit status as a value: a code, a signal name, or null when there is none to show. */
internal fun exitValue(exit: ExitRecord): String? =
    when (exit) {
        is ExitRecord.Code -> exit.code.toString()
        is ExitRecord.Signal -> exit.name
        is ExitRecord.Ambiguous255 -> "255"
        is ExitRecord.SessionLost, is ExitRecord.NoStatus -> null
    }
