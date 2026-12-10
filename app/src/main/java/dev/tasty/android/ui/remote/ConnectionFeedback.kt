package dev.tasty.android.ui.remote

import dev.tasty.android.net.SshCause
import io.github.tasty_terminal.tasty.R
import uniffi.tasty_net.HostKeyReasonKind
import uniffi.tasty_net.SshFailure

/**
 * What a feedback reads from the screen that shows it: the host's [alias], the SFTP request time
 * in seconds ([sftpTimeoutSeconds], the library's `sftp.request_timeout`) and the button of the
 * two local network causes, read from the permission state when the feedback is made
 * ([localNetworkAction]).
 */
class FeedbackPlace(
    val alias: String,
    val sftpTimeoutSeconds: Long,
    val localNetwork: () -> FeedbackAction,
)

/**
 * The feedback of an SSH cause ([SshCause]), or null for one that shows nothing (cancelled, or
 * closed by the app). The text that came with a cause is read from the library's fields, never
 * from its `toString`.
 *
 * Only conversion lives here: the `when` lists every cause without `else`, so a cause a later
 * version adds stops the build until it is placed.
 */
fun connectionFeedback(
    cause: SshCause,
    place: FeedbackPlace,
): Feedback? =
    when (cause) {
        is SshCause.Cancelled, is SshCause.Closed -> {
            null
        }

        is SshCause.AuthFailed -> {
            failed(
                words(R.string.conn_auth_failed),
                detail = details(cause.failure.tried.joinToString(", ")),
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        is SshCause.HostKeyUnknown -> {
            failed(
                words(R.string.conn_host_key_unknown),
                words(R.string.conn_host_key_unknown_body),
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        is SshCause.HostKeyRefused -> {
            failed(
                words(R.string.conn_host_key_rejected),
                words(R.string.conn_host_key_rejected_body, hostKeyReasonWords(cause.failure.reason)),
                detail = details(hostKeyReason(cause.failure.reason)),
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        // The user name popup, or the SSH config guidance popup, gives the way on.
        is SshCause.UserRequired -> {
            failed(words(R.string.conn_user_missing))
        }

        is SshCause.SshConfigProblem -> {
            failed(
                words(R.string.conn_config_problem),
                detail = fromConfig(configText(cause.failure)),
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        is SshCause.LocalNetworkDenied -> {
            failed(
                words(R.string.conn_local_denied),
                words(R.string.conn_local_denied_body),
                actions = listOf(place.localNetwork()),
            )
        }

        is SshCause.LocalNetworkBlocked -> {
            failed(
                words(R.string.conn_local_blocked),
                words(R.string.conn_local_blocked_body, cause.failure.host, cause.failure.addr),
                actions = listOf(place.localNetwork()),
            )
        }

        is SshCause.SessionRequestFailed -> {
            failed(
                words(R.string.conn_channel_failed_title),
                words(R.string.conn_channel_failed_body),
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        is SshCause.ConnectFailed -> {
            failed(
                words(R.string.conn_failed, place.alias),
                detail = details(connectText(cause.failure)),
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        // Causes of a remote Tasty: the reading screens do not reach one, so they keep one sentence.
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
            failed(words(R.string.feedback_remote_tasty), actions = listOf(FeedbackAction.TryAgain))
        }

        is SshCause.AppError -> {
            failed(
                words(R.string.conn_app_error),
                detail = details(cause.failure.javaClass.simpleName),
                actions = listOf(FeedbackAction.TryAgain),
            )
        }
    }

/** Why a host key was refused, in words; one this version has no words for is "other", its text under Details. */
internal fun hostKeyReasonWords(reason: HostKeyReasonKind): Words =
    when (reason) {
        is HostKeyReasonKind.Changed -> words(R.string.conn_host_key_reason_changed)
        is HostKeyReasonKind.Revoked -> words(R.string.conn_host_key_reason_revoked)
        is HostKeyReasonKind.RevokedListUnreadable -> words(R.string.conn_host_key_reason_revoked_list)
        is HostKeyReasonKind.RsaTooSmall -> words(R.string.conn_host_key_reason_rsa_short)
        is HostKeyReasonKind.Unknown, is HostKeyReasonKind.Other -> words(R.string.conn_host_key_reason_other)
    }

/** Why a host key was refused, as values only: where it was read. The words in the band say the kind. */
internal fun hostKeyReason(reason: HostKeyReasonKind): String =
    when (reason) {
        is HostKeyReasonKind.Changed -> "${reason.file}:${reason.line}"
        is HostKeyReasonKind.Revoked -> "${reason.file}${reason.line?.let { ":$it" }.orEmpty()}"
        is HostKeyReasonKind.Unknown -> "unknown"
        is HostKeyReasonKind.RevokedListUnreadable -> reason.file
        is HostKeyReasonKind.RsaTooSmall -> "RSA ${reason.bits} bits, RequiredRSASize ${reason.required}"
        is HostKeyReasonKind.Other -> reason.detail
    }

/** The configuration text of a refused configuration, or null. */
private fun configText(failure: SshFailure): String? =
    when (failure) {
        is SshFailure.ConfigRefused -> listOfNotNull(failure.refusal.origin, failure.refusal.message).joinToString(": ")

        is SshFailure.NotFound -> failure.searched.joinToString("\n")

        is SshFailure.TargetUnresolved -> failure.detail

        is SshFailure.UserRequired,
        is SshFailure.BackendUnavailable,
        is SshFailure.Connect,
        is SshFailure.TimedOut,
        is SshFailure.HostKey,
        is SshFailure.AuthFailed,
        is SshFailure.LocalNetworkDenied,
        is SshFailure.LocalNetworkBlocked,
        is SshFailure.Session,
        is SshFailure.Other,
        -> null
    }

/** The local reason of a connection that failed, when the library gave one as text. */
private fun connectText(failure: Any): String? =
    (failure as? SshFailure.Connect)?.detail ?: (failure as? SshFailure.Other)?.detail
