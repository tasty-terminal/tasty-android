package dev.tasty.android.ui.remote

import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshKeyException
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.net.KeyNameBusyException
import dev.tasty.android.net.KeyVaultException
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.SshKeyImportException
import dev.tasty.android.net.SshTargetException
import dev.tasty.android.net.StopReason
import dev.tasty.android.net.sshCause
import io.github.tasty_terminal.tasty.R
import uniffi.tasty_net.SetupFailure
import uniffi.tasty_net.SshTargetFailure
import java.io.IOException

/**
 * The feedback of the app's own failures around a profile: opening (the [OpenFailure]s that are
 * not about the files), the SSH files, the profile file, the key store, keys and their import,
 * the file picker's stream, a profile deleted while it opened, and missing app signals.
 *
 * A failure at the app's edge is an error with the kind's words and, under Details, the reason
 * text that came with it. A save adds "Not saved. Nothing changed." over them ([notSaved]).
 *
 * Only conversion lives here: each `when` lists every variant without `else`, so a variant a
 * later version adds stops the build until it is placed.
 */
fun openFeedback(
    failure: OpenFailure,
    place: FeedbackPlace,
): Feedback? =
    when (failure) {
        is OpenFailure.Ssh -> {
            connectionFeedback(failure.cause, place)
        }

        is OpenFailure.Sftp -> {
            fileFeedback(failure.failure, place)
        }

        is OpenFailure.Exec -> {
            sshCause(failure.failure)?.let { connectionFeedback(it, place) } ?: commandFeedback()
        }

        is OpenFailure.Setup -> {
            setupFeedback(failure.failure)
        }

        is OpenFailure.Files -> {
            sshFileFeedback(failure.failure)
        }

        is OpenFailure.Target -> {
            targetFeedback(failure.failure)
        }

        is OpenFailure.ProfileStore -> {
            profileFileFeedback(failure.failure)
        }

        is OpenFailure.ProfileMissing -> {
            profileGoneFeedback()
        }

        is OpenFailure.NoSignals -> {
            noSignalsFeedback()
        }
    }

/** Why a registration stopped before it ended, in words. */
fun stopReasonWords(reason: StopReason): Words =
    when (reason) {
        StopReason.UserCancel, StopReason.OwnerGone -> words(R.string.conn_cancelled)
        StopReason.Background -> words(R.string.conn_background_title)
        StopReason.NetworkChanged -> words(R.string.conn_network_changed_title)
        StopReason.NetworkLost -> words(R.string.conn_no_network_title)
        StopReason.ProfileChanged, StopReason.RegistrationChanged -> words(R.string.inspect_stopped_changed)
        StopReason.PassphraseTimedOut -> words(R.string.inspect_stopped_passphrase)
    }

/** A command that failed for a reason of its own; the Git screens show their own. */
private fun commandFeedback(): Feedback =
    failed(words(R.string.feedback_command_failed), actions = listOf(FeedbackAction.TryAgain))

/**
 * The app signals could not start. A try again is offered: the next activity start starts them
 * again, and a network notice can come while they are missing.
 */
fun noSignalsFeedback(): Feedback =
    failed(
        words(R.string.conn_no_signal_title),
        words(R.string.conn_no_signal_body),
        actions = listOf(FeedbackAction.TryAgain),
    )

/** The host was deleted while it opened: the screen has nothing left to show. */
fun profileGoneFeedback(): Feedback =
    failed(words(R.string.conn_profile_gone_title), actions = listOf(FeedbackAction.GoToRemote))

/** SSH could not start; every kind has the same words. */
fun setupFeedback(failure: SetupFailure): Feedback =
    failed(words(R.string.fail_setup), detail = details(failure.javaClass.simpleName))

/** The host could not be registered with SSH; every kind has the same words. */
fun targetFailureFeedback(failure: SshTargetFailure): Feedback =
    failed(words(R.string.fail_target), detail = details(failure.javaClass.simpleName))

fun targetFeedback(failure: SshTargetException): Feedback {
    val key = failure.subject
    val reason = details(reasonText(failure.cause))
    return when (failure.kind) {
        SshTargetException.Kind.AliasNotDestination -> {
            failed(words(R.string.fail_alias_not_destination), detail = details(key))
        }

        SshTargetException.Kind.KeyMissing -> {
            failed(words(R.string.fail_key_missing, key))
        }

        SshTargetException.Kind.KeyStore -> {
            failed(words(R.string.fail_key_store), detail = reason)
        }

        SshTargetException.Kind.KeyUnreadable -> {
            failed(words(R.string.fail_key_unreadable, key), detail = reason)
        }

        SshTargetException.Kind.KeyUnsupported -> {
            failed(words(R.string.fail_key_unsupported, key), detail = reason)
        }

        SshTargetException.Kind.PassphraseRequired -> {
            failed(words(R.string.fail_passphrase_required, key))
        }

        SshTargetException.Kind.WrongPassphrase -> {
            failed(words(R.string.fail_wrong_passphrase, key), actions = listOf(FeedbackAction.TryAgain))
        }

        SshTargetException.Kind.KeyFailed -> {
            failed(words(R.string.fail_key_failed, key), detail = reason)
        }

        SshTargetException.Kind.Changed -> {
            failed(words(R.string.fail_changed))
        }

        SshTargetException.Kind.ProfileStore -> {
            failed(words(R.string.fail_profile_store), detail = reason)
        }

        SshTargetException.Kind.Refused -> {
            failed(words(R.string.fail_target_refused), detail = reason)
        }

        SshTargetException.Kind.Closed -> {
            failed(words(R.string.fail_target_closed))
        }
    }
}

fun sshFileFeedback(failure: SshFileException): Feedback {
    val reason = details(sshFileReason(failure))
    return when (failure) {
        is SshFileException.Changed -> {
            failed(words(R.string.config_conflict_band), detail = reason)
        }

        is SshFileException.NotEditable -> {
            failed(words(R.string.feedback_config_not_editable), detail = reason)
        }

        is SshFileException.InvalidName -> {
            failed(words(R.string.fail_key_name), detail = reason)
        }

        is SshFileException.InvalidContent -> {
            failed(words(R.string.fail_public_line), detail = reason)
        }

        is SshFileException.TooLarge -> {
            failed(words(R.string.fail_too_large), detail = reason)
        }

        is SshFileException.Unsafe -> {
            failed(words(R.string.fail_unsafe), detail = reason)
        }

        is SshFileException.Io -> {
            failed(words(R.string.fail_io), detail = reason)
        }

        is SshFileException.Unsupported -> {
            failed(words(R.string.fail_unsupported), detail = reason)
        }
    }
}

fun profileFileFeedback(failure: SshProfileException): Feedback {
    val reason = details(profileReason(failure))
    return when (failure) {
        is SshProfileException.BadFile -> failed(words(R.string.fail_profile_bad_file), detail = reason)
        is SshProfileException.Invalid -> failed(words(R.string.fail_profile_invalid), detail = reason)
        is SshProfileException.TooLarge -> failed(words(R.string.fail_profile_too_large), detail = reason)
        is SshProfileException.Random -> failed(words(R.string.fail_random), detail = reason)
        is SshProfileException.Io -> failed(words(R.string.fail_io), detail = reason)
        is SshProfileException.Unsupported -> failed(words(R.string.fail_unsupported), detail = reason)
    }
}

fun keyVaultFeedback(failure: KeyVaultException): Feedback {
    val reason = details(failure.message)
    return when (failure.kind) {
        KeyVaultException.Kind.InvalidName -> failed(words(R.string.fail_key_name), detail = reason)
        KeyVaultException.Kind.TooLarge -> failed(words(R.string.fail_too_large), detail = reason)
        KeyVaultException.Kind.BadFormat -> failed(words(R.string.fail_vault_bad_format), detail = reason)
        KeyVaultException.Kind.KeyMissing -> failed(words(R.string.fail_vault_key_missing), detail = reason)
        KeyVaultException.Kind.KeyInvalidated -> failed(words(R.string.fail_vault_key_invalidated), detail = reason)
        KeyVaultException.Kind.Unauthentic -> failed(words(R.string.fail_vault_unauthentic), detail = reason)
        KeyVaultException.Kind.Keystore -> failed(words(R.string.fail_vault_keystore), detail = reason)
        KeyVaultException.Kind.Storage -> failed(words(R.string.fail_vault_storage), detail = reason)
    }
}

fun keyMakeFeedback(failure: SshKeyException): Feedback {
    val reason = details(keyReason(failure))
    return when (failure) {
        is SshKeyException.InvalidComment -> failed(words(R.string.fail_import_comment), detail = reason)
        is SshKeyException.Random -> failed(words(R.string.fail_random), detail = reason)
    }
}

fun keyImportFeedback(failure: SshKeyImportException): Feedback {
    val reason = details(failure.message)
    return when (failure.kind) {
        SshKeyImportException.Kind.Empty -> failed(words(R.string.fail_import_empty), detail = reason)
        SshKeyImportException.Kind.NotText -> failed(words(R.string.fail_import_not_text), detail = reason)
        SshKeyImportException.Kind.Unsupported -> failed(words(R.string.fail_import_unsupported), detail = reason)
    }
}

/** The file picker's stream failed while a key file was read. */
fun keyFileReadFeedback(failure: IOException): Feedback =
    failed(words(R.string.fail_picker), detail = details(failure.message), actions = listOf(FeedbackAction.TryAgain))

/** A key name was being deleted: make, import or save once the delete ended. */
fun keyNameBusyFeedback(failure: KeyNameBusyException): Feedback =
    failed(words(R.string.key_blocked_deleting_band, failure.name))

/**
 * The reason text of a failure the app made or read: its own field, never a library value's
 * `toString`. A failure of another kind gives its class name only.
 */
internal fun reasonText(failure: Throwable?): String? {
    if (failure == null) return null
    (failure as? SshProfileException)?.let { return profileReason(it) }
    (failure as? SshFileException)?.let { return sshFileReason(it) }
    (failure as? SshKeyException)?.let { return keyReason(it) }
    (failure as? KeyVaultException)?.let { return it.message }
    (failure as? SshKeyImportException)?.let { return it.message }
    (failure as? KeyNameBusyException)?.let { return it.message }
    (failure as? IOException)?.let { return it.message }
    return failure.javaClass.simpleName
}

private fun profileReason(failure: SshProfileException): String =
    when (failure) {
        is SshProfileException.BadFile -> failure.reason
        is SshProfileException.Invalid -> failure.reason
        is SshProfileException.TooLarge -> failure.reason
        is SshProfileException.Random -> failure.reason
        is SshProfileException.Io -> failure.reason
        is SshProfileException.Unsupported -> failure.reason
    }

private fun sshFileReason(failure: SshFileException): String =
    when (failure) {
        is SshFileException.InvalidName -> failure.reason
        is SshFileException.InvalidContent -> failure.reason
        is SshFileException.Changed -> failure.reason
        is SshFileException.NotEditable -> failure.reason
        is SshFileException.TooLarge -> failure.reason
        is SshFileException.Unsafe -> failure.reason
        is SshFileException.Io -> failure.reason
        is SshFileException.Unsupported -> failure.reason
    }

private fun keyReason(failure: SshKeyException): String =
    when (failure) {
        is SshKeyException.InvalidComment -> failure.reason
        is SshKeyException.Random -> failure.reason
    }
