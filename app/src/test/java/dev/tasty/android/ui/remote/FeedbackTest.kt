package dev.tasty.android.ui.remote

import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshKeyException
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.net.KeyNameBusyException
import dev.tasty.android.net.KeyVaultException
import dev.tasty.android.net.SshCause
import dev.tasty.android.net.SshKeyImportException
import dev.tasty.android.net.SshTargetException
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.EffectiveTargetRecord
import uniffi.tasty_net.ExitRecord
import uniffi.tasty_net.HandshakeFailure
import uniffi.tasty_net.HostKeyReasonKind
import uniffi.tasty_net.RefusalRecord
import uniffi.tasty_net.Rejection
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SshFailure
import uniffi.tasty_net.TunnelFailure
import java.io.IOException
import java.time.Duration

/**
 * The feedback of each failure variant, against a table with one row per variant. The tables
 * are checked to name every variant the types have, so a variant added later fails here until
 * its row is written. Built without the native library: the library values' `toString` calls
 * it, so the feedback reads only their fields, and only the feedback values are compared.
 */
class FeedbackTest {
    private val offered = FeedbackAction.RequestPermission
    private val place = FeedbackPlace("build-box", 10) { offered }

    private val authFailed = SshFailure.AuthFailed("me", "box", listOf("publickey", "password"), emptyList())
    private val hostKey = SshFailure.HostKey("box", "ssh-ed25519", HostKeyReasonKind.Unknown)
    private val changedKey = SshFailure.HostKey("box", "ssh-ed25519", HostKeyReasonKind.Changed("known_hosts", 3u))
    private val target = EffectiveTargetRecord("box", 22u, "me", "")
    private val refusal = RefusalRecord("unknown_keyword", "identitesonly", "config line 14", "Bad option")

    private fun error(
        title: Int,
        vararg args: Any,
        body: Words? = null,
        detail: FeedbackText? = null,
        actions: List<FeedbackAction> = emptyList(),
    ) = Feedback(FeedbackTone.Error, Words(title, args.toList()), body, detail, actions)

    private val tryAgain = listOf(FeedbackAction.TryAgain)
    private val reconnect = listOf(FeedbackAction.Reconnect)
    private val remoteTasty = error(R.string.feedback_remote_tasty, actions = tryAgain)
    private val hostKeyUnknown =
        error(R.string.conn_host_key_unknown, body = words(R.string.conn_host_key_unknown_body), actions = tryAgain)

    /** One value of each [SshCause] variant and its feedback. */
    private val causeCases: List<Pair<SshCause, Feedback?>> =
        listOf(
            SshCause.Cancelled to null,
            SshCause.Closed to null,
            SshCause.AuthFailed(authFailed) to
                error(R.string.conn_auth_failed, detail = details("publickey, password"), actions = tryAgain),
            SshCause.HostKeyUnknown(hostKey) to
                hostKeyUnknown,
            SshCause.HostKeyRefused(changedKey) to
                error(
                    R.string.conn_host_key_rejected,
                    body = words(R.string.conn_host_key_rejected_body, words(R.string.conn_host_key_reason_changed)),
                    detail = details("known_hosts:3"),
                    actions = tryAgain,
                ),
            SshCause.UserRequired(SshFailure.UserRequired("box")) to error(R.string.conn_user_missing),
            SshCause.SshConfigProblem(SshFailure.ConfigRefused(refusal, emptyList())) to
                error(
                    R.string.conn_config_problem,
                    detail = fromConfig("config line 14: Bad option"),
                    actions = tryAgain,
                ),
            SshCause.LocalNetworkDenied(SshFailure.LocalNetworkDenied("box")) to
                error(
                    R.string.conn_local_denied,
                    body = words(R.string.conn_local_denied_body),
                    actions = listOf(offered),
                ),
            SshCause.LocalNetworkBlocked(SshFailure.LocalNetworkBlocked("box.local", "192.0.2.1")) to
                error(
                    R.string.conn_local_blocked,
                    body = words(R.string.conn_local_blocked_body, "box.local", "192.0.2.1"),
                    actions = listOf(offered),
                ),
            SshCause.SessionRequestFailed(SshFailure.Session("lost")) to
                error(
                    R.string.conn_channel_failed_title,
                    body = words(R.string.conn_channel_failed_body),
                    actions = tryAgain,
                ),
            SshCause.ConnectFailed(SshFailure.Connect("box", 22u, "connection refused")) to
                error(R.string.conn_failed, "build-box", detail = details("connection refused"), actions = tryAgain),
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
            SshCause.AppError("app") to error(R.string.conn_app_error, detail = details("String"), actions = tryAgain),
        )

    /** One value of each [SftpFailure] variant and its feedback. */
    private val sftpCases: List<Pair<SftpFailure, Feedback?>> =
        listOf(
            SftpFailure.Ssh(hostKey) to
                hostKeyUnknown,
            SftpFailure.Cancelled() to null,
            SftpFailure.AlreadyClosed() to null,
            SftpFailure.PermissionDenied() to error(R.string.file_permission_denied),
            SftpFailure.NotFound() to error(R.string.file_not_found),
            SftpFailure.SubsystemUnavailable() to
                error(R.string.file_subsystem, body = words(R.string.file_subsystem_body)),
            SftpFailure.EndedBeforeSftp(ExitRecord.Code(1u), "This account is not available.") to
                error(
                    R.string.file_ended,
                    body = words(R.string.file_ended_body, "1"),
                    detail = fromRemote("This account is not available."),
                ),
            SftpFailure.SessionLost() to error(R.string.file_lost, actions = reconnect),
            SftpFailure.Timeout() to error(R.string.file_timeout, 10L, actions = tryAgain),
            SftpFailure.ChannelTimeout(Duration.ofSeconds(30)) to error(R.string.file_lost, actions = reconnect),
            SftpFailure.Other(4u, "Failure") to error(R.string.file_other, "4", detail = fromRemote("Failure")),
            SftpFailure.UnknownSshTarget("box") to error(R.string.file_unknown_target),
            SftpFailure.NoSshSetup() to error(R.string.file_no_setup),
        )

    /** Each [SshTargetException.Kind] and its feedback, for a failure about the subject "id". */
    private val targetCases: Map<SshTargetException.Kind, Feedback> =
        mapOf(
            SshTargetException.Kind.AliasNotDestination to
                error(R.string.fail_alias_not_destination, detail = details("id")),
            SshTargetException.Kind.KeyMissing to error(R.string.fail_key_missing, "id"),
            SshTargetException.Kind.KeyStore to error(R.string.fail_key_store),
            SshTargetException.Kind.KeyUnreadable to error(R.string.fail_key_unreadable, "id"),
            SshTargetException.Kind.KeyUnsupported to error(R.string.fail_key_unsupported, "id"),
            SshTargetException.Kind.KeyFailed to error(R.string.fail_key_failed, "id"),
            SshTargetException.Kind.PassphraseRequired to error(R.string.fail_passphrase_required, "id"),
            SshTargetException.Kind.WrongPassphrase to error(R.string.fail_wrong_passphrase, "id", actions = tryAgain),
            SshTargetException.Kind.Changed to error(R.string.fail_changed),
            SshTargetException.Kind.ProfileStore to error(R.string.fail_profile_store),
            SshTargetException.Kind.Refused to error(R.string.fail_target_refused),
            SshTargetException.Kind.Closed to error(R.string.fail_target_closed),
        )

    /** One value of each [SshProfileException] variant and its feedback. */
    private val profileCases: List<Pair<SshProfileException, Feedback>> =
        listOf(
            SshProfileException.BadFile("r") to error(R.string.fail_profile_bad_file, detail = details("r")),
            SshProfileException.Invalid("r") to error(R.string.fail_profile_invalid, detail = details("r")),
            SshProfileException.TooLarge("r") to error(R.string.fail_profile_too_large, detail = details("r")),
            SshProfileException.Random("r") to error(R.string.fail_random, detail = details("r")),
            SshProfileException.Io("r") to error(R.string.fail_io, detail = details("r")),
            SshProfileException.Unsupported("r") to error(R.string.fail_unsupported, detail = details("r")),
        )

    /** One value of each [SshFileException] variant and its feedback. */
    private val fileCases: List<Pair<SshFileException, Feedback>> =
        listOf(
            SshFileException.InvalidName("r") to error(R.string.fail_key_name, detail = details("r")),
            SshFileException.InvalidContent("r") to error(R.string.fail_public_line, detail = details("r")),
            SshFileException.Changed("r") to error(R.string.config_conflict_band, detail = details("r")),
            SshFileException.NotEditable("r") to error(R.string.feedback_config_not_editable, detail = details("r")),
            SshFileException.TooLarge("r") to error(R.string.fail_too_large, detail = details("r")),
            SshFileException.Unsafe("r") to error(R.string.fail_unsafe, detail = details("r")),
            SshFileException.Io("r") to error(R.string.fail_io, detail = details("r")),
            SshFileException.Unsupported("r") to error(R.string.fail_unsupported, detail = details("r")),
        )

    /** One value of each [SshKeyException] variant and its feedback. */
    private val keyCases: List<Pair<SshKeyException, Feedback>> =
        listOf(
            SshKeyException.InvalidComment("r") to error(R.string.fail_import_comment, detail = details("r")),
            SshKeyException.Random("r") to error(R.string.fail_random, detail = details("r")),
        )

    /** Each [KeyVaultException.Kind] and its words; every one carries its message under Details. */
    private val vaultCases: Map<KeyVaultException.Kind, Int> =
        mapOf(
            KeyVaultException.Kind.InvalidName to R.string.fail_key_name,
            KeyVaultException.Kind.TooLarge to R.string.fail_too_large,
            KeyVaultException.Kind.BadFormat to R.string.fail_vault_bad_format,
            KeyVaultException.Kind.Unauthentic to R.string.fail_vault_unauthentic,
            KeyVaultException.Kind.KeyMissing to R.string.fail_vault_key_missing,
            KeyVaultException.Kind.KeyInvalidated to R.string.fail_vault_key_invalidated,
            KeyVaultException.Kind.Keystore to R.string.fail_vault_keystore,
            KeyVaultException.Kind.Storage to R.string.fail_vault_storage,
        )

    /** Each [SshKeyImportException.Kind] and its words; every one carries its message under Details. */
    private val importCases: Map<SshKeyImportException.Kind, Int> =
        mapOf(
            SshKeyImportException.Kind.Empty to R.string.fail_import_empty,
            SshKeyImportException.Kind.NotText to R.string.fail_import_not_text,
            SshKeyImportException.Kind.Unsupported to R.string.fail_import_unsupported,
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
        checkCovers(SshProfileException::class.java, profileCases.map { it.first }, 6)
        checkCovers(SshFileException::class.java, fileCases.map { it.first }, 8)
        checkCovers(SshKeyException::class.java, keyCases.map { it.first }, 2)
        assertEquals(SshTargetException.Kind.entries.toSet(), targetCases.keys)
        assertEquals(KeyVaultException.Kind.entries.toSet(), vaultCases.keys)
        assertEquals(SshKeyImportException.Kind.entries.toSet(), importCases.keys)
    }

    @Test
    fun eachVariantGivesTheFeedbackOfItsRow() {
        for ((cause, expected) in causeCases) {
            assertEquals(cause.javaClass.simpleName, expected, connectionFeedback(cause, place))
        }
        for ((failure, expected) in sftpCases) {
            assertEquals(failure.javaClass.simpleName, expected, fileFeedback(failure, place))
        }
        for ((kind, expected) in targetCases) {
            assertEquals(kind.name, expected, targetFeedback(SshTargetException(kind, "id")))
        }
        for ((failure, expected) in profileCases) {
            assertEquals(failure.javaClass.simpleName, expected, profileFileFeedback(failure))
        }
        for ((failure, expected) in fileCases) {
            assertEquals(failure.javaClass.simpleName, expected, sshFileFeedback(failure))
        }
        for ((failure, expected) in keyCases) {
            assertEquals(failure.javaClass.simpleName, expected, keyMakeFeedback(failure))
        }
        for ((kind, title) in vaultCases) {
            val expected = error(title, detail = details("message"))
            assertEquals(kind.name, expected, keyVaultFeedback(KeyVaultException(kind, "message")))
        }
        for ((kind, title) in importCases) {
            val expected = error(title, detail = details("message"))
            assertEquals(kind.name, expected, keyImportFeedback(SshKeyImportException(kind, "message")))
        }
    }

    @Test
    fun aTargetFailureCarriesTheReasonOfItsCause() {
        val cause = KeyVaultException(KeyVaultException.Kind.Storage, "read failed")
        assertEquals(
            error(R.string.fail_key_store, detail = details("read failed")),
            targetFeedback(SshTargetException(SshTargetException.Kind.KeyStore, "id", cause = cause)),
        )
        val profile = SshProfileException.Io("open failed")
        assertEquals(
            error(R.string.fail_profile_store, detail = details("open failed")),
            targetFeedback(SshTargetException(SshTargetException.Kind.ProfileStore, "id", cause = profile)),
        )
    }

    @Test
    fun theOtherFailuresAtTheEdgeHaveTheirWords() {
        assertEquals(
            error(R.string.conn_no_signal_title, body = words(R.string.conn_no_signal_body), actions = tryAgain),
            noSignalsFeedback(),
        )
        assertEquals(
            error(R.string.conn_profile_gone_title, actions = listOf(FeedbackAction.GoToRemote)),
            profileGoneFeedback(),
        )
        assertEquals(
            error(R.string.fail_picker, detail = details("stream closed"), actions = tryAgain),
            keyFileReadFeedback(IOException("stream closed")),
        )
        assertEquals(
            error(R.string.key_blocked_deleting_band, "work"),
            keyNameBusyFeedback(KeyNameBusyException("work")),
        )
    }

    @Test
    fun sftpOtherSaysLostOnlyWithoutACode() {
        assertEquals(
            error(R.string.file_other_no_code, detail = details("unexpected end"), actions = reconnect),
            fileFeedback(SftpFailure.Other(null, "unexpected end"), place),
        )
        // An exit with no status to show leaves the body out.
        assertEquals(
            error(R.string.file_ended),
            fileFeedback(SftpFailure.EndedBeforeSftp(ExitRecord.NoStatus, ""), place),
        )
    }

    @Test
    fun eachHostKeyReasonHasItsWords() {
        assertEquals(
            words(R.string.conn_host_key_reason_changed),
            hostKeyReasonWords(HostKeyReasonKind.Changed("/k", 3u)),
        )
        assertEquals(
            words(R.string.conn_host_key_reason_revoked),
            hostKeyReasonWords(HostKeyReasonKind.Revoked("/k", null)),
        )
        assertEquals(
            words(R.string.conn_host_key_reason_revoked_list),
            hostKeyReasonWords(HostKeyReasonKind.RevokedListUnreadable("/r")),
        )
        assertEquals(
            words(R.string.conn_host_key_reason_rsa_short),
            hostKeyReasonWords(HostKeyReasonKind.RsaTooSmall(1024u, 2048u)),
        )
        assertEquals(words(R.string.conn_host_key_reason_other), hostKeyReasonWords(HostKeyReasonKind.Other("said no")))
        assertEquals(words(R.string.conn_host_key_reason_other), hostKeyReasonWords(HostKeyReasonKind.Unknown))
    }

    @Test
    fun theHostKeyReasonIsReadFromItsFields() {
        assertEquals("/k:3", hostKeyReason(HostKeyReasonKind.Changed("/k", 3u)))
        assertEquals("/k", hostKeyReason(HostKeyReasonKind.Revoked("/k", null)))
        assertEquals("/k:4", hostKeyReason(HostKeyReasonKind.Revoked("/k", 4u)))
        assertEquals("unknown", hostKeyReason(HostKeyReasonKind.Unknown))
        assertEquals("/r", hostKeyReason(HostKeyReasonKind.RevokedListUnreadable("/r")))
        assertEquals("RSA 1024 bits, RequiredRSASize 2048", hostKeyReason(HostKeyReasonKind.RsaTooSmall(1024u, 2048u)))
        assertEquals("said no", hostKeyReason(HostKeyReasonKind.Other("said no")))
    }

    @Test
    fun aSaveThatFailedSaysNothingChangedOverTheKind() {
        val saved = notSaved(profileFileFeedback(SshProfileException.Invalid("alias taken")))
        assertEquals(
            Feedback(
                FeedbackTone.Error,
                words(R.string.save_failed),
                words(R.string.fail_profile_invalid),
                details("alias taken"),
                closable = true,
            ),
            saved,
        )
    }

    @Test
    fun theLocalNetworkButtonFollowsThePermissionState() {
        assertEquals(FeedbackAction.TryAgain, localNetworkAction(granted = true, canAskAgain = false))
        assertEquals(FeedbackAction.RequestPermission, localNetworkAction(granted = false, canAskAgain = true))
        assertEquals(FeedbackAction.OpenSettings, localNetworkAction(granted = false, canAskAgain = false))
    }

    @Test
    fun eachButtonHasItsOwnWords() {
        val labels = FeedbackAction.entries.map { it.label }
        assertEquals(12, labels.size)
        assertEquals(labels.size, labels.toSet().size)
    }

    @Test
    fun blankTextIsNoText() {
        assertEquals(null, details(" "))
        assertEquals(null, fromRemote(""))
        assertEquals(null, fromConfig(null))
    }

    @Test
    fun theTextOthersSentStaysOutOfTheText() {
        val feedback = checkNotNull(fileFeedback(SftpFailure.Other(4u, "secret words"), place))
        assertFalse(feedback.toString().contains("secret"))
        assertTrue(feedback.toString().contains("Remote"))
    }
}
