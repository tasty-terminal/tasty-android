package dev.tasty.android.ui.remote

import dev.tasty.android.net.AppStopReason
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.StopReason
import dev.tasty.android.remote.git.CommandFailure
import dev.tasty.android.remote.git.GitFault
import dev.tasty.android.remote.git.Rejection
import dev.tasty.android.remote.git.RepoRefusal
import dev.tasty.android.remote.git.UnavailableReason
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import uniffi.tasty_net.ExecStreamKind

/**
 * What the Git page reads to word a fault: the host's [place], the shell in effect ([shell], as
 * the head shows it; null before detection), the Git version ([version]), the time limit in
 * seconds of the command that ran ([limitSeconds]), what the remote wrote to stderr ([stderr]),
 * whether a lost connection is waiting for a network to come back ([networkBack]), and why the
 * app stopped a command that had already ended ([thenStopped]).
 */
class GitPlace(
    val place: FeedbackPlace,
    val shell: String? = null,
    val version: String? = null,
    val limitSeconds: Long = 0,
    val stderr: String? = null,
    val networkBack: Boolean = false,
    val thenStopped: AppStopReason? = null,
)

/**
 * The words and buttons of a Git fault, or null for one that shows nothing (the page went away).
 * Every failure has Try again, but a lost session and a lost network have Reconnect, a host that
 * is not registered or has no SSH has none, and the path's own refusals have none: Back leads out
 * and opening the page again tries again. A shell that is not known has Set shell.
 *
 * Only conversion lives here: each `when` lists every variant without `else`, so a variant a later
 * version adds stops the build until it is placed.
 */
fun gitFeedback(
    fault: GitFault,
    at: GitPlace,
): Feedback? {
    val again = listOf(FeedbackAction.TryAgain)
    val remote = fromRemote(at.stderr)
    return when (fault) {
        is GitFault.Connection -> {
            connectionFeedback(fault.cause, at.place)
        }

        is GitFault.Open -> {
            if (fault.failure == OpenFailure.ProfileMissing) {
                profileGoneFeedback()
            } else {
                openFeedback(fault.failure, at.place)?.withTryAgain()
            }
        }

        is GitFault.Stopped -> {
            stoppedFeedback(fault.reason, at.networkBack)
        }

        is GitFault.Closed -> {
            closedFeedback(fault.reason, at.networkBack)
        }

        is GitFault.AppStopped -> {
            when (fault.reason) {
                AppStopReason.UserCancel -> cancelledFeedback()
                AppStopReason.AppTimeout -> failed(words(R.string.file_timeout, at.limitSeconds), actions = again)
                AppStopReason.DisplayLimit -> failed(words(R.string.git_cut_band), actions = again)
            }
        }

        is GitFault.Command -> {
            commandFeedback(fault, at)
        }

        is GitFault.Signal -> {
            failed(words(R.string.git_signal_title, fault.name), detail = fromRemote(fault.message), actions = again)
        }

        GitFault.SessionLost -> {
            failed(words(R.string.conn_session_lost_title), actions = listOf(FeedbackAction.Reconnect))
        }

        GitFault.NoStatus -> {
            failed(words(R.string.git_no_exit_title), detail = remote, actions = again)
        }

        is GitFault.Ambiguous255 -> {
            failed(
                words(R.string.git_exit_255_title),
                words(R.string.git_exit_255_body),
                fromRemote(fault.stderrTail),
                again,
            )
        }

        // The command's own end is the result; a stop of the app after it is said too.
        is GitFault.Exit -> {
            val then = at.thenStopped?.let { words(R.string.git_then_stopped, stopWords(it, at)) }
            failed(words(R.string.git_exit_title, fault.code), then, remote, again)
        }

        is GitFault.Repository -> {
            repositoryFeedback(fault.reason, remote)
        }

        is GitFault.Unavailable -> {
            unavailableFeedback(fault.reason, at)
        }

        is GitFault.Refused -> {
            when (fault.rejection) {
                Rejection.Empty, Rejection.Character, Rejection.TrailingBackslash -> {
                    failed(
                        words(R.string.git_path_chars_title, at.shell.orEmpty()),
                        words(R.string.git_path_chars_body),
                    )
                }

                // A fixed part of the app's own command: a defect, which trying again does not mend.
                Rejection.FixedSyntax -> {
                    failed(words(R.string.git_exec_other), detail = details(fault.rejection.name))
                }
            }
        }

        is GitFault.Unreadable -> {
            failed(words(R.string.git_exec_other), detail = details(fault.what), actions = again)
        }

        GitFault.CombinedDiff -> {
            failed(words(R.string.git_exec_other), detail = details("diff --cc"), actions = again)
        }

        GitFault.WorktreesUnsupported -> {
            failed(words(R.string.git_off_worktrees_old), detail = remote)
        }
    }
}

/** Why the app stopped a command, as a sentence. */
private fun stopWords(
    reason: AppStopReason,
    at: GitPlace,
): Words =
    when (reason) {
        AppStopReason.UserCancel -> words(R.string.conn_cancelled)
        AppStopReason.AppTimeout -> words(R.string.file_timeout, at.limitSeconds)
        AppStopReason.DisplayLimit -> words(R.string.git_cut_band)
    }

/** A failure the screens share, with Try again added when it has no button. */
private fun Feedback.withTryAgain(): Feedback =
    if (actions.isEmpty()) copy(actions = listOf(FeedbackAction.TryAgain)) else this

/** Cancelled by the user: no failure, and Try again. */
private fun cancelledFeedback(): Feedback =
    Feedback(FeedbackTone.Empty, words(R.string.conn_cancelled), actions = listOf(FeedbackAction.TryAgain))

private fun stoppedFeedback(
    reason: StopReason,
    networkBack: Boolean,
): Feedback? =
    when (reason) {
        StopReason.UserCancel, StopReason.PassphraseTimedOut -> {
            cancelledFeedback()
        }

        // The page opens it again once when the app comes back.
        StopReason.Background -> {
            Feedback(FeedbackTone.Info, words(R.string.conn_reopenable_title), words(R.string.conn_background_body))
        }

        StopReason.NetworkLost -> {
            gitNoNetworkFeedback(networkBack)
        }

        StopReason.NetworkChanged -> {
            failed(words(R.string.conn_network_changed_title), actions = listOf(FeedbackAction.Reconnect))
        }

        // The host was being saved, or its registration changed meanwhile: nothing ran.
        StopReason.ProfileChanged, StopReason.RegistrationChanged -> {
            failed(words(R.string.host_busy), actions = listOf(FeedbackAction.TryAgain))
        }

        StopReason.OwnerGone -> {
            null
        }
    }

private fun closedFeedback(
    reason: CloseReason,
    networkBack: Boolean,
): Feedback? =
    when (reason) {
        CloseReason.Background -> {
            Feedback(FeedbackTone.Info, words(R.string.conn_reopenable_title), words(R.string.conn_background_body))
        }

        CloseReason.NetworkLost -> {
            gitNoNetworkFeedback(networkBack)
        }

        CloseReason.NetworkChanged -> {
            failed(words(R.string.conn_network_changed_title), actions = listOf(FeedbackAction.Reconnect))
        }

        CloseReason.ProfileRemoved -> {
            profileGoneFeedback()
        }

        // The page closed it, or the command already ended: nothing to show.
        CloseReason.Owner, CloseReason.Late, CloseReason.Ended -> {
            null
        }
    }

/** Closed for want of a network; [back] says one came back since. */
private fun gitNoNetworkFeedback(back: Boolean): Feedback =
    if (back) {
        Feedback(
            FeedbackTone.Info,
            words(R.string.conn_reopenable_title),
            words(R.string.conn_network_back_body),
            actions = listOf(FeedbackAction.Reconnect),
        )
    } else {
        failed(
            words(R.string.conn_no_network_title),
            words(R.string.conn_no_network_closed),
            actions = listOf(FeedbackAction.Reconnect),
        )
    }

private fun commandFeedback(
    fault: GitFault.Command,
    at: GitPlace,
): Feedback? {
    val again = listOf(FeedbackAction.TryAgain)
    return when (fault.kind) {
        CommandFailure.EmptyCommand -> {
            failed(words(R.string.git_exec_empty), actions = again)
        }

        CommandFailure.BufferFull -> {
            val stream =
                when (fault.stream) {
                    ExecStreamKind.STDOUT -> "stdout"
                    ExecStreamKind.STDERR -> "stderr"
                    null -> ""
                }
            failed(
                words(R.string.git_exec_overflow_title, stream),
                words(R.string.git_exec_overflow_body),
                actions = again,
            )
        }

        CommandFailure.LibraryDeadline -> {
            failed(words(R.string.file_timeout, at.limitSeconds), actions = again)
        }

        CommandFailure.Cancelled -> {
            cancelledFeedback()
        }

        CommandFailure.ChannelIdle -> {
            failed(words(R.string.git_exec_idle), actions = again)
        }

        CommandFailure.UnknownTarget -> {
            failed(words(R.string.file_unknown_target))
        }

        CommandFailure.NoSetup -> {
            failed(words(R.string.file_no_setup))
        }

        CommandFailure.StdinClosed, CommandFailure.AlreadyClosed, CommandFailure.Other -> {
            failed(words(R.string.git_exec_other), detail = details(fault.detail ?: fault.kind.name), actions = again)
        }
    }
}

/** The path's own refusals: in place of the page, with what Git wrote, and no button. */
private fun repositoryFeedback(
    reason: RepoRefusal,
    remote: FeedbackText?,
): Feedback =
    when (reason) {
        RepoRefusal.PathMissing, RepoRefusal.PathDenied, RepoRefusal.NotAFolder -> {
            failed(words(R.string.git_path_failed_title), detail = remote)
        }

        RepoRefusal.NotARepository -> {
            failed(words(R.string.git_not_repo_title), detail = remote)
        }

        RepoRefusal.UnsafeOwnership -> {
            failed(words(R.string.git_safe_dir_title), words(R.string.git_safe_dir_body), remote)
        }

        RepoRefusal.Other -> {
            failed(words(R.string.git_path_failed_title), detail = remote, actions = listOf(FeedbackAction.TryAgain))
        }
    }

private fun unavailableFeedback(
    reason: UnavailableReason,
    at: GitPlace,
): Feedback {
    val setShell = listOf(FeedbackAction.SetShell)
    return when (reason) {
        // The probe could not tell the shell, whether Git is there or its version: the user sets the shell.
        UnavailableReason.ShellUnknown, UnavailableReason.GitUnknown, UnavailableReason.VersionUnknown -> {
            failed(words(R.string.git_shell_unknown_title), words(R.string.git_shell_unknown_body), actions = setShell)
        }

        UnavailableReason.TargetDiffers -> {
            failed(
                words(R.string.git_target_differs_title),
                words(R.string.git_target_differs_body),
                actions = setShell,
            )
        }

        // Settled by the probe's Git mark: setting the shell would not help.
        UnavailableReason.GitMissing -> {
            failed(words(R.string.git_missing_title))
        }

        UnavailableReason.GitTooOld -> {
            failed(words(R.string.git_too_old_title, at.version.orEmpty()), words(R.string.git_too_old_body))
        }

        // These turn off only the way between Explorer and Git; the page shows them as a reason line.
        UnavailableReason.PathSchemeUnknown -> {
            failed(words(R.string.git_wt_explorer_off, words(R.string.cross_path_style_unknown)))
        }

        UnavailableReason.SftpTargetDiffers -> {
            failed(words(R.string.git_wt_explorer_off, words(R.string.cross_target_differs)))
        }

        UnavailableReason.ShellCannotCarry -> {
            failed(words(R.string.git_off_view_shell, "", at.shell.orEmpty()))
        }
    }
}
