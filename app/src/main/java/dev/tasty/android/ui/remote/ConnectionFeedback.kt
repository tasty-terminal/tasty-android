package dev.tasty.android.ui.remote

import dev.tasty.android.R
import dev.tasty.android.net.SshCause

/**
 * The feedback of an SSH cause ([SshCause]), or null for one that shows nothing (cancelled, or
 * closed by the app). [localNetwork] gives the button of the two local network causes, read from
 * the permission state when the feedback is made ([localNetworkAction]).
 *
 * Only conversion lives here: the `when` lists every cause without `else`, so a cause a later
 * version adds stops the build until it is placed.
 */
fun connectionFeedback(
    cause: SshCause,
    localNetwork: () -> FeedbackAction,
): Feedback? =
    when (cause) {
        is SshCause.Cancelled, is SshCause.Closed -> {
            null
        }

        is SshCause.AuthFailed -> {
            Feedback(
                R.string.feedback_sign_in_title,
                R.string.feedback_auth_failed,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        is SshCause.HostKeyUnknown -> {
            Feedback(
                R.string.feedback_host_key_title,
                R.string.feedback_host_key_unknown,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        is SshCause.HostKeyRefused -> {
            Feedback(R.string.feedback_host_key_title, R.string.feedback_host_key_refused)
        }

        is SshCause.UserRequired -> {
            Feedback(
                R.string.feedback_config_title,
                R.string.feedback_user_required,
                args = listOf(cause.failure.host),
                actions = listOf(FeedbackAction.EditConfig),
            )
        }

        is SshCause.SshConfigProblem -> {
            Feedback(
                R.string.feedback_config_title,
                R.string.feedback_config_problem,
                actions = listOf(FeedbackAction.EditConfig),
            )
        }

        is SshCause.LocalNetworkDenied -> {
            Feedback(
                R.string.feedback_local_network_title,
                R.string.feedback_local_network_denied,
                actions = listOf(localNetwork()),
            )
        }

        is SshCause.LocalNetworkBlocked -> {
            Feedback(
                R.string.feedback_local_network_title,
                R.string.feedback_local_network_blocked,
                args = listOf(cause.failure.addr),
                actions = listOf(localNetwork()),
            )
        }

        is SshCause.SessionRequestFailed -> {
            Feedback(
                R.string.feedback_connection_title,
                R.string.feedback_session_request_failed,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        is SshCause.ConnectFailed -> {
            Feedback(
                R.string.feedback_connection_title,
                R.string.feedback_connect_failed,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        is SshCause.RemoteNotRunning,
        is SshCause.RemoteExited,
        is SshCause.RemoteAnswerUnreadable,
        is SshCause.DiscoveryTimedOut,
        is SshCause.DiscoveryConnectFailed,
        is SshCause.RemoteNotListening,
        is SshCause.TunnelFailed,
        is SshCause.TargetMismatch,
        is SshCause.ChannelRefused,
        is SshCause.PeerBrokeProtocol,
        is SshCause.PeerRejected,
        is SshCause.PeerUnverified,
        -> {
            Feedback(
                R.string.feedback_connection_title,
                R.string.feedback_remote_tasty,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        is SshCause.AppError -> {
            Feedback(
                R.string.feedback_app_title,
                R.string.feedback_app_error,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }
    }
