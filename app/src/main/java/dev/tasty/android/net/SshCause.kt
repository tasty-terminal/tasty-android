package dev.tasty.android.net

import uniffi.tasty_net.DiscoveryFailureKind
import uniffi.tasty_net.ExecFailure
import uniffi.tasty_net.HandshakeFailure
import uniffi.tasty_net.HostKeyReasonKind
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SshFailure
import uniffi.tasty_net.TunnelFailure

/**
 * What a screen tells about a failed SSH open: the cause only. Whether to offer another try is
 * the library's answer ([HandshakeFailure.isRetryable]); exec and SFTP failures have none. The
 * names are drafts; the screens decide the words.
 *
 * Every `when` here lists the variants of the library's types without `else`, so a variant a
 * later version adds stops the build until it is placed.
 */
sealed interface SshCause {
    /** Cancelled by the app: no screen. */
    data object Cancelled : SshCause

    /**
     * Signing in failed: the server refused every way that was tried, or a question of a way (a
     * password, for one) got no answer from the app and the attempt ended there.
     */
    data class AuthFailed(
        val failure: SshFailure.AuthFailed,
    ) : SshCause

    /**
     * An unknown host key was not accepted. The same value comes when the question was not
     * answered or was refused and when `StrictHostKeyChecking yes` asked nothing, so the two are
     * not told apart.
     */
    data class HostKeyUnknown(
        val failure: SshFailure.HostKey,
    ) : SshCause

    /** A host key refused for its [SshFailure.HostKey.reason]: changed, revoked and the like. */
    data class HostKeyRefused(
        val failure: SshFailure.HostKey,
    ) : SshCause

    /** No user name for the host. */
    data class UserRequired(
        val failure: SshFailure.UserRequired,
    ) : SshCause

    /** The SSH configuration was refused, or no host or backend came out of it. */
    data class SshConfigProblem(
        val failure: SshFailure,
    ) : SshCause

    /**
     * The app did not allow the connection to a host on the local network: its local network
     * check said no, gave no answer in time, threw, or was not asked because too many waited. The
     * reason is not told apart; a screen reads the permission state again when it shows this.
     */
    data class LocalNetworkDenied(
        val failure: SshFailure.LocalNetworkDenied,
    ) : SshCause

    /**
     * Android blocked the connection to [SshFailure.LocalNetworkBlocked.addr] for the local
     * network permission, as the failed socket reported it. It can come for an address the app
     * was not asked about.
     */
    data class LocalNetworkBlocked(
        val failure: SshFailure.LocalNetworkBlocked,
    ) : SshCause

    /**
     * A channel or session request on the SSH connection failed, for example when a server does
     * not answer the request of an exec channel in time. It does not tell that the whole shared
     * SSH session is lost.
     */
    data class SessionRequestFailed(
        val failure: SshFailure.Session,
    ) : SshCause

    /** The connection failed; [failure] is the detail. */
    data class ConnectFailed(
        val failure: Any,
    ) : SshCause

    /** No remote Tasty seems to run: a guess from the port discovery. */
    data class RemoteNotRunning(
        val exitCode: Int?,
    ) : SshCause

    /** The remote Tasty ended, as the remote side says. */
    data class RemoteExited(
        val exitCode: Int?,
    ) : SshCause

    /** The remote answer could not be read; the remote Tasty may be another version. */
    data class RemoteAnswerUnreadable(
        val exitCode: Int?,
    ) : SshCause

    /** The port discovery took too long. */
    data class DiscoveryTimedOut(
        val exitCode: Int?,
    ) : SshCause

    /** The SSH connection of the port discovery failed without an SSH cause. */
    data class DiscoveryConnectFailed(
        val exitCode: Int?,
    ) : SshCause

    /** The remote Tasty does not take connections on its port. */
    data class RemoteNotListening(
        val remotePort: UShort,
    ) : SshCause

    /** The tunnel failed for a reason of its own. */
    data class TunnelFailed(
        val failure: TunnelFailure,
    ) : SshCause

    /** The port discovery and the tunnel reached different targets; check the configuration. */
    data class TargetMismatch(
        val failure: HandshakeFailure.TargetMismatch,
    ) : SshCause

    /** The remote side refused the tunnel channel. */
    data class ChannelRefused(
        val code: UInt,
    ) : SshCause

    /** The peer broke the handshake. */
    data class PeerBrokeProtocol(
        val failure: HandshakeFailure.Protocol,
    ) : SshCause

    /** The peer refused; the reason may be passing, as `Busy` is. */
    data class PeerRejected(
        val failure: HandshakeFailure.Rejected,
    ) : SshCause

    /** The peer could not be verified. */
    data class PeerUnverified(
        val failure: HandshakeFailure,
    ) : SshCause

    /** A failure the app's own calls should not cause; [failure] is the detail. */
    data class AppError(
        val failure: Any,
    ) : SshCause

    /** The app closed the SFTP session: no error screen. */
    data object Closed : SshCause
}

/** The cause of a failed SSH open ([uniffi.tasty_net.TastyNet.openSshRequest] and attach). */
fun sshCause(failure: HandshakeFailure): SshCause =
    when (failure) {
        is HandshakeFailure.Discovery -> {
            val ssh = failure.ssh
            if (ssh != null) sshCause(ssh) else discoveryCause(failure.kind, failure.exitCode)
        }

        is HandshakeFailure.Tunnel -> {
            tunnelCause(failure.failure)
        }

        is HandshakeFailure.Ssh -> {
            sshCause(failure.failure)
        }

        is HandshakeFailure.RemoteListenerAbsent -> {
            SshCause.RemoteNotListening(failure.remotePort)
        }

        is HandshakeFailure.TargetMismatch -> {
            SshCause.TargetMismatch(failure)
        }

        is HandshakeFailure.ChannelOpenRefused -> {
            SshCause.ChannelRefused(failure.code)
        }

        is HandshakeFailure.Cancelled -> {
            SshCause.Cancelled
        }

        is HandshakeFailure.Protocol -> {
            SshCause.PeerBrokeProtocol(failure)
        }

        is HandshakeFailure.Rejected -> {
            SshCause.PeerRejected(failure)
        }

        is HandshakeFailure.Refused,
        is HandshakeFailure.SignatureInvalid,
        is HandshakeFailure.PeerKeyMismatch,
        is HandshakeFailure.PeerMismatch,
        is HandshakeFailure.SelfAttach,
        is HandshakeFailure.PeerTooOld,
        -> {
            SshCause.PeerUnverified(failure)
        }

        is HandshakeFailure.TimedOut,
        is HandshakeFailure.PeerClosed,
        is HandshakeFailure.Io,
        is HandshakeFailure.ConnectIo,
        is HandshakeFailure.Other,
        -> {
            SshCause.ConnectFailed(failure)
        }

        // P2P variants do not come on the SSH path; they are kept apart for the build check.
        is HandshakeFailure.Closed,
        is HandshakeFailure.P2pConnect,
        is HandshakeFailure.P2pTimedOut,
        is HandshakeFailure.P2pIo,
        is HandshakeFailure.P2pUnavailable,
        is HandshakeFailure.NoPath,
        -> {
            SshCause.ConnectFailed(failure)
        }

        // The app registers its targets with port discovery on a TastyNet with SSH.
        is HandshakeFailure.UnknownSshTarget,
        is HandshakeFailure.NoPortDiscovery,
        is HandshakeFailure.NoSshSetup,
        is HandshakeFailure.Store,
        is HandshakeFailure.NoCredential,
        is HandshakeFailure.InvalidTimeouts,
        is HandshakeFailure.MessageTooLong,
        is HandshakeFailure.InvalidDeviceId,
        is HandshakeFailure.AlreadyClosed,
        is HandshakeFailure.NotBulkCapable,
        is HandshakeFailure.ParentEnded,
        -> {
            SshCause.AppError(failure)
        }
    }

/** The cause an [SshFailure] gives, wherever it is nested. */
fun sshCause(failure: SshFailure): SshCause =
    when (failure) {
        is SshFailure.AuthFailed -> {
            SshCause.AuthFailed(failure)
        }

        is SshFailure.HostKey -> {
            when (failure.reason) {
                is HostKeyReasonKind.Unknown -> {
                    SshCause.HostKeyUnknown(failure)
                }

                is HostKeyReasonKind.Changed,
                is HostKeyReasonKind.Revoked,
                is HostKeyReasonKind.RevokedListUnreadable,
                is HostKeyReasonKind.RsaTooSmall,
                is HostKeyReasonKind.Other,
                -> {
                    SshCause.HostKeyRefused(failure)
                }
            }
        }

        is SshFailure.UserRequired -> {
            SshCause.UserRequired(failure)
        }

        is SshFailure.ConfigRefused,
        is SshFailure.NotFound,
        is SshFailure.TargetUnresolved,
        -> {
            SshCause.SshConfigProblem(failure)
        }

        is SshFailure.LocalNetworkDenied -> {
            SshCause.LocalNetworkDenied(failure)
        }

        is SshFailure.LocalNetworkBlocked -> {
            SshCause.LocalNetworkBlocked(failure)
        }

        is SshFailure.Session -> {
            SshCause.SessionRequestFailed(failure)
        }

        is SshFailure.Connect,
        is SshFailure.TimedOut,
        is SshFailure.Other,
        -> {
            SshCause.ConnectFailed(failure)
        }

        // The mobile build has the embedded backend only.
        is SshFailure.BackendUnavailable -> {
            SshCause.AppError(failure)
        }
    }

/**
 * The SSH cause of a failed SSH command, or null for a failure that is not about the SSH
 * connection; the screens of the commands place those.
 */
fun sshCause(failure: ExecFailure): SshCause? =
    when (failure) {
        is ExecFailure.Ssh -> {
            sshCause(failure.failure)
        }

        is ExecFailure.EmptyCommand,
        is ExecFailure.OutputLimitExceeded,
        is ExecFailure.TimedOut,
        is ExecFailure.Cancelled,
        is ExecFailure.ChannelTimeout,
        is ExecFailure.StdinClosed,
        is ExecFailure.UnknownSshTarget,
        is ExecFailure.NoSshSetup,
        is ExecFailure.AlreadyClosed,
        is ExecFailure.Other,
        -> {
            null
        }
    }

/**
 * The SSH cause of a failed SFTP call, or null for a failure that is not about the SSH
 * connection; the file screens place those.
 */
fun sshCause(failure: SftpFailure): SshCause? =
    when (failure) {
        is SftpFailure.Ssh -> {
            sshCause(failure.failure)
        }

        is SftpFailure.PermissionDenied,
        is SftpFailure.NotFound,
        is SftpFailure.SubsystemUnavailable,
        is SftpFailure.EndedBeforeSftp,
        is SftpFailure.SessionLost,
        is SftpFailure.Timeout,
        is SftpFailure.ChannelTimeout,
        is SftpFailure.Cancelled,
        is SftpFailure.Other,
        is SftpFailure.UnknownSshTarget,
        is SftpFailure.NoSshSetup,
        is SftpFailure.AlreadyClosed,
        -> {
            null
        }
    }

/**
 * What to show for an SFTP call that returns after the app force-closed its session: whatever it
 * returns, a value or any SFTP failure (a call already running can still end with the server's
 * answer), is thrown away as [SshCause.Closed], not shown as an error. A throwable that is not an
 * SFTP failure is thrown again.
 */
fun sshCauseAfterForceClose(result: Result<*>): SshCause {
    val failure = result.exceptionOrNull() ?: return SshCause.Closed
    if (failure !is SftpFailure) throw failure
    return SshCause.Closed
}

private fun tunnelCause(failure: TunnelFailure): SshCause =
    when (failure) {
        is TunnelFailure.Ssh -> sshCause(failure.failure)

        is TunnelFailure.LocalPort,
        is TunnelFailure.ReadyTimeout,
        is TunnelFailure.Other,
        -> SshCause.TunnelFailed(failure)
    }

/** A port discovery failure without an SSH cause, by its kind. */
private fun discoveryCause(
    kind: DiscoveryFailureKind,
    exitCode: Int?,
): SshCause =
    when (kind) {
        DiscoveryFailureKind.REMOTE_INSTANCE_NOT_RUNNING -> SshCause.RemoteNotRunning(exitCode)
        DiscoveryFailureKind.REMOTE_INSTANCE_EXITED -> SshCause.RemoteExited(exitCode)
        DiscoveryFailureKind.PORT_PARSE_FAILED -> SshCause.RemoteAnswerUnreadable(exitCode)
        DiscoveryFailureKind.TIMED_OUT -> SshCause.DiscoveryTimedOut(exitCode)
        DiscoveryFailureKind.SSH_CONNECTION_FAILED -> SshCause.DiscoveryConnectFailed(exitCode)
        DiscoveryFailureKind.CANCELLED -> SshCause.Cancelled
    }
