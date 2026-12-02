package dev.tasty.android.ui.remote

import dev.tasty.android.R
import dev.tasty.android.net.KeyVaultException
import dev.tasty.android.net.SshCause
import dev.tasty.android.net.SshKeyImportException
import dev.tasty.android.net.SshTargetException
import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.tasty_net.EffectiveTargetRecord
import uniffi.tasty_net.HandshakeFailure
import uniffi.tasty_net.HostKeyReasonKind
import uniffi.tasty_net.Rejection
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SshFailure
import uniffi.tasty_net.TunnelFailure
import java.time.Duration

/**
 * The feedback of each failure variant, against a table with one row per variant. The tables
 * are checked to name every variant the types have, so a variant added later fails here until
 * its row is written. Built without the native library: the library values' `toString` calls
 * it, so only the feedback values are compared.
 */
class FeedbackTest {
    private val offered = FeedbackAction.RequestPermission
    private val localNetwork = { offered }

    private val authFailed = SshFailure.AuthFailed("me", "box", listOf("publickey"), emptyList())
    private val hostKey = SshFailure.HostKey("box", "ssh-ed25519", HostKeyReasonKind.Unknown)
    private val target = EffectiveTargetRecord("box", 22u, "me", "")

    private fun tryAgain(
        title: Int,
        message: Int,
        remoteText: String? = null,
    ) = Feedback(title, message, actions = listOf(FeedbackAction.TryAgain), remoteText = remoteText)

    private val remoteTasty = tryAgain(R.string.feedback_connection_title, R.string.feedback_remote_tasty)
    private val appError = tryAgain(R.string.feedback_app_title, R.string.feedback_app_error)

    /** One value of each [SshCause] variant and its feedback. */
    private val causeCases: List<Pair<SshCause, Feedback?>> =
        listOf(
            SshCause.Cancelled to null,
            SshCause.Closed to null,
            SshCause.AuthFailed(authFailed) to
                tryAgain(R.string.feedback_sign_in_title, R.string.feedback_auth_failed),
            SshCause.HostKeyUnknown(hostKey) to
                tryAgain(R.string.feedback_host_key_title, R.string.feedback_host_key_unknown),
            SshCause.HostKeyRefused(hostKey) to
                Feedback(R.string.feedback_host_key_title, R.string.feedback_host_key_refused),
            SshCause.UserRequired(SshFailure.UserRequired("box")) to
                Feedback(
                    R.string.feedback_config_title,
                    R.string.feedback_user_required,
                    args = listOf("box"),
                    actions = listOf(FeedbackAction.EditConfig),
                ),
            SshCause.SshConfigProblem(SshFailure.NotFound(listOf("config"))) to
                Feedback(
                    R.string.feedback_config_title,
                    R.string.feedback_config_problem,
                    actions = listOf(FeedbackAction.EditConfig),
                ),
            SshCause.LocalNetworkDenied(SshFailure.LocalNetworkDenied("box")) to
                Feedback(
                    R.string.feedback_local_network_title,
                    R.string.feedback_local_network_denied,
                    actions = listOf(offered),
                ),
            SshCause.LocalNetworkBlocked(SshFailure.LocalNetworkBlocked("box", "192.0.2.1")) to
                Feedback(
                    R.string.feedback_local_network_title,
                    R.string.feedback_local_network_blocked,
                    args = listOf("192.0.2.1"),
                    actions = listOf(offered),
                ),
            SshCause.SessionRequestFailed(SshFailure.Session("lost")) to
                tryAgain(R.string.feedback_connection_title, R.string.feedback_session_request_failed),
            SshCause.ConnectFailed(SshFailure.Other("other")) to
                tryAgain(R.string.feedback_connection_title, R.string.feedback_connect_failed),
            SshCause.RemoteNotRunning(1) to remoteTasty,
            SshCause.RemoteExited(null) to remoteTasty,
            SshCause.RemoteAnswerUnreadable(0) to remoteTasty,
            SshCause.DiscoveryTimedOut(null) to remoteTasty,
            SshCause.DiscoveryConnectFailed(255) to remoteTasty,
            SshCause.RemoteNotListening(7000u) to remoteTasty,
            SshCause.TunnelFailed(TunnelFailure.Other("other")) to remoteTasty,
            SshCause.TargetMismatch(HandshakeFailure.TargetMismatch(target, target)) to remoteTasty,
            SshCause.ChannelRefused(2u) to remoteTasty,
            SshCause.PeerBrokeProtocol(HandshakeFailure.Protocol("bad frame")) to remoteTasty,
            SshCause.PeerRejected(HandshakeFailure.Rejected(Rejection.Busy, "busy", null)) to remoteTasty,
            SshCause.PeerUnverified(HandshakeFailure.Protocol("unverified")) to remoteTasty,
            SshCause.AppError("app") to appError,
        )

    /** One value of each [SftpFailure] variant and its feedback. */
    private val sftpCases: List<Pair<SftpFailure, Feedback?>> =
        listOf(
            SftpFailure.Ssh(hostKey) to
                tryAgain(R.string.feedback_host_key_title, R.string.feedback_host_key_unknown),
            SftpFailure.Cancelled() to null,
            SftpFailure.AlreadyClosed() to null,
            SftpFailure.PermissionDenied() to
                Feedback(R.string.feedback_files_title, R.string.feedback_file_permission_denied),
            SftpFailure.NotFound() to Feedback(R.string.feedback_files_title, R.string.feedback_file_not_found),
            SftpFailure.SubsystemUnavailable() to
                Feedback(R.string.feedback_files_title, R.string.feedback_sftp_unavailable),
            SftpFailure.EndedBeforeSftp(null, "remote words") to
                tryAgain(R.string.feedback_files_title, R.string.feedback_sftp_ended_before, "remote words"),
            SftpFailure.SessionLost() to tryAgain(R.string.feedback_files_title, R.string.feedback_session_lost),
            SftpFailure.Timeout() to tryAgain(R.string.feedback_files_title, R.string.feedback_file_timeout),
            SftpFailure.ChannelTimeout(Duration.ofSeconds(30)) to
                tryAgain(R.string.feedback_files_title, R.string.feedback_file_timeout),
            SftpFailure.Other(null, "detail") to
                tryAgain(R.string.feedback_files_title, R.string.feedback_file_other, "detail"),
            SftpFailure.UnknownSshTarget("box") to appError,
            SftpFailure.NoSshSetup() to appError,
        )

    /** Each [SshTargetException.Kind] and its feedback, for a failure about the subject "id". */
    private val targetCases: Map<SshTargetException.Kind, Feedback> =
        mapOf(
            SshTargetException.Kind.AliasNotDestination to
                Feedback(R.string.feedback_profile_title, R.string.feedback_alias_not_destination, listOf("id")),
            SshTargetException.Kind.KeyMissing to
                Feedback(R.string.feedback_key_title, R.string.feedback_key_missing, listOf("id")),
            SshTargetException.Kind.KeyStore to
                Feedback(R.string.feedback_key_title, R.string.feedback_key_store, listOf("id")),
            SshTargetException.Kind.KeyUnreadable to
                Feedback(R.string.feedback_key_title, R.string.feedback_key_unreadable, listOf("id")),
            SshTargetException.Kind.KeyUnsupported to
                Feedback(R.string.feedback_key_title, R.string.feedback_key_unreadable, listOf("id")),
            SshTargetException.Kind.KeyFailed to
                Feedback(R.string.feedback_key_title, R.string.feedback_key_unreadable, listOf("id")),
            SshTargetException.Kind.PassphraseRequired to
                Feedback(
                    R.string.feedback_key_title,
                    R.string.feedback_passphrase_required,
                    listOf("id"),
                    listOf(FeedbackAction.TryAgain),
                ),
            SshTargetException.Kind.WrongPassphrase to
                Feedback(
                    R.string.feedback_key_title,
                    R.string.feedback_wrong_passphrase,
                    listOf("id"),
                    listOf(FeedbackAction.TryAgain),
                ),
            SshTargetException.Kind.Changed to
                tryAgain(R.string.feedback_profile_title, R.string.feedback_profile_changed),
            SshTargetException.Kind.ProfileStore to
                tryAgain(R.string.feedback_profile_title, R.string.feedback_profile_file),
            SshTargetException.Kind.Refused to
                Feedback(R.string.feedback_profile_title, R.string.feedback_target_refused),
            SshTargetException.Kind.Closed to appError,
        )

    /** Each [KeyVaultException.Kind] and its feedback. */
    private val vaultCases: Map<KeyVaultException.Kind, Feedback> =
        mapOf(
            KeyVaultException.Kind.InvalidName to
                Feedback(R.string.feedback_key_title, R.string.feedback_key_name_invalid),
            KeyVaultException.Kind.TooLarge to Feedback(R.string.feedback_key_title, R.string.feedback_file_too_large),
            KeyVaultException.Kind.BadFormat to Feedback(R.string.feedback_key_title, R.string.feedback_key_damaged),
            KeyVaultException.Kind.Unauthentic to Feedback(R.string.feedback_key_title, R.string.feedback_key_damaged),
            KeyVaultException.Kind.KeyMissing to Feedback(R.string.feedback_key_title, R.string.feedback_key_lost),
            KeyVaultException.Kind.KeyInvalidated to Feedback(R.string.feedback_key_title, R.string.feedback_key_lost),
            KeyVaultException.Kind.Keystore to tryAgain(R.string.feedback_key_title, R.string.feedback_storage_failed),
            KeyVaultException.Kind.Storage to tryAgain(R.string.feedback_key_title, R.string.feedback_storage_failed),
        )

    /** Each [SshKeyImportException.Kind] and its feedback. */
    private val importCases: Map<SshKeyImportException.Kind, Feedback> =
        mapOf(
            SshKeyImportException.Kind.Empty to Feedback(R.string.feedback_key_title, R.string.feedback_key_file_empty),
            SshKeyImportException.Kind.NotText to
                Feedback(R.string.feedback_key_title, R.string.feedback_key_file_not_text),
            SshKeyImportException.Kind.Unsupported to
                Feedback(R.string.feedback_key_title, R.string.feedback_key_file_putty),
        )

    /** The names of the variant classes nested in [type]. */
    private fun variants(type: Class<*>): Set<String> =
        type.declaredClasses
            .filter { it != type && type.isAssignableFrom(it) }
            .map { it.simpleName }
            .toSet()

    /** Every variant of [type] has exactly one row, and the count is the table's. */
    private fun checkCovers(
        type: Class<*>,
        values: List<Any>,
        count: Int,
    ) {
        val names = values.map { it.javaClass.simpleName }
        assertEquals(type.simpleName, names.size, names.toSet().size)
        assertEquals(type.simpleName, variants(type), names.toSet())
        assertEquals(type.simpleName, count, names.size)
    }

    @Test
    fun everyVariantHasARow() {
        checkCovers(SshCause::class.java, causeCases.map { it.first }, 24)
        checkCovers(SftpFailure::class.java, sftpCases.map { it.first }, 13)
        assertEquals(SshTargetException.Kind.entries.toSet(), targetCases.keys)
        assertEquals(KeyVaultException.Kind.entries.toSet(), vaultCases.keys)
        assertEquals(SshKeyImportException.Kind.entries.toSet(), importCases.keys)
    }

    @Test
    fun eachVariantGivesTheFeedbackOfItsRow() {
        for ((cause, expected) in causeCases) {
            assertEquals(cause.javaClass.simpleName, expected, connectionFeedback(cause, localNetwork))
        }
        for ((failure, expected) in sftpCases) {
            assertEquals(failure.javaClass.simpleName, expected, fileFeedback(failure, localNetwork))
        }
        for ((kind, expected) in targetCases) {
            assertEquals(kind.name, expected, targetFeedback(SshTargetException(kind, "id")))
        }
        for ((kind, expected) in vaultCases) {
            assertEquals(kind.name, expected, keyVaultFeedback(KeyVaultException(kind, "message")))
        }
        for ((kind, expected) in importCases) {
            assertEquals(kind.name, expected, keyImportFeedback(SshKeyImportException(kind, "message")))
        }
    }

    @Test
    fun theLocalNetworkButtonFollowsThePermissionState() {
        assertEquals(FeedbackAction.TryAgain, localNetworkAction(granted = true, canAskAgain = false))
        assertEquals(FeedbackAction.RequestPermission, localNetworkAction(granted = false, canAskAgain = true))
        assertEquals(FeedbackAction.OpenSettings, localNetworkAction(granted = false, canAskAgain = false))
    }

    @Test
    fun theRemoteTextStaysOutOfTheText() {
        val feedback = fileFeedback(SftpFailure.Other(null, "secret words"), localNetwork)
        assertEquals("Feedback(actions=[TryAgain], remoteText=true)", feedback.toString())
    }
}
