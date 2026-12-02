package dev.tasty.android.ui.remote

import dev.tasty.android.R
import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshKeyException
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.net.KeyNameBusyException
import dev.tasty.android.net.KeyVaultException
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.SshKeyImportException
import dev.tasty.android.net.SshTargetException
import dev.tasty.android.net.sshCause
import uniffi.tasty_net.SetupFailure
import uniffi.tasty_net.SshTargetFailure
import java.io.IOException

/**
 * The feedback of the app's own failures around a profile: opening (the [OpenFailure]s that are
 * not about the files), the SSH files, the profile file, the key store, keys and their import,
 * the file picker's stream, a config that changed after it was read, and missing app signals.
 *
 * Only conversion lives here: each `when` lists every variant without `else`, so a variant a
 * later version adds stops the build until it is placed.
 */
fun openFeedback(
    failure: OpenFailure,
    localNetwork: () -> FeedbackAction,
): Feedback? =
    when (failure) {
        is OpenFailure.Ssh -> {
            connectionFeedback(failure.cause, localNetwork)
        }

        is OpenFailure.Sftp -> {
            fileFeedback(failure.failure, localNetwork)
        }

        is OpenFailure.Exec -> {
            sshCause(failure.failure)?.let { connectionFeedback(it, localNetwork) } ?: commandFeedback()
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
            Feedback(R.string.feedback_profile_title, R.string.feedback_profile_missing)
        }

        is OpenFailure.NoSignals -> {
            noSignalsFeedback()
        }
    }

/** A command that failed for a reason of its own; the Git screens show their own. */
private fun commandFeedback(): Feedback =
    Feedback(
        R.string.feedback_connection_title,
        R.string.feedback_command_failed,
        actions = listOf(FeedbackAction.TryAgain),
    )

/**
 * The app signals could not start. A try again is offered: the next activity start starts them
 * again, and a network notice can come while they are missing.
 */
fun noSignalsFeedback(): Feedback =
    Feedback(R.string.feedback_app_title, R.string.feedback_no_signals, actions = listOf(FeedbackAction.TryAgain))

fun setupFeedback(failure: SetupFailure): Feedback =
    when (failure) {
        is SetupFailure.InvalidSshSetting, is SetupFailure.InvalidSshHome -> {
            Feedback(R.string.feedback_config_title, R.string.feedback_ssh_setup)
        }

        is SetupFailure.Identity,
        is SetupFailure.P2p,
        is SetupFailure.InvalidAddress,
        is SetupFailure.InvalidDeviceId,
        is SetupFailure.InvalidSetting,
        is SetupFailure.InvalidInstanceId,
        is SetupFailure.InvalidCapabilities,
        -> {
            Feedback(
                R.string.feedback_app_title,
                R.string.feedback_app_error,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }
    }

fun targetFailureFeedback(failure: SshTargetFailure): Feedback =
    when (failure) {
        is SshTargetFailure.EmptyAlias,
        is SshTargetFailure.EmptyDestination,
        is SshTargetFailure.EmptyDiscoveryField,
        -> {
            Feedback(R.string.feedback_profile_title, R.string.feedback_profile_invalid)
        }

        is SshTargetFailure.NoSshSetup, is SshTargetFailure.UnknownSshTarget -> {
            Feedback(
                R.string.feedback_app_title,
                R.string.feedback_app_error,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }
    }

fun targetFeedback(failure: SshTargetException): Feedback =
    when (failure.kind) {
        SshTargetException.Kind.AliasNotDestination -> {
            Feedback(
                R.string.feedback_profile_title,
                R.string.feedback_alias_not_destination,
                args = listOf(failure.subject),
            )
        }

        SshTargetException.Kind.KeyMissing -> {
            Feedback(R.string.feedback_key_title, R.string.feedback_key_missing, args = listOf(failure.subject))
        }

        SshTargetException.Kind.KeyStore -> {
            Feedback(R.string.feedback_key_title, R.string.feedback_key_store, args = listOf(failure.subject))
        }

        SshTargetException.Kind.KeyUnreadable,
        SshTargetException.Kind.KeyUnsupported,
        SshTargetException.Kind.KeyFailed,
        -> {
            Feedback(R.string.feedback_key_title, R.string.feedback_key_unreadable, args = listOf(failure.subject))
        }

        SshTargetException.Kind.PassphraseRequired -> {
            Feedback(
                R.string.feedback_key_title,
                R.string.feedback_passphrase_required,
                args = listOf(failure.subject),
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        SshTargetException.Kind.WrongPassphrase -> {
            Feedback(
                R.string.feedback_key_title,
                R.string.feedback_wrong_passphrase,
                args = listOf(failure.subject),
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        SshTargetException.Kind.Changed -> {
            Feedback(
                R.string.feedback_profile_title,
                R.string.feedback_profile_changed,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        SshTargetException.Kind.ProfileStore -> {
            Feedback(
                R.string.feedback_profile_title,
                R.string.feedback_profile_file,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }

        SshTargetException.Kind.Refused -> {
            Feedback(R.string.feedback_profile_title, R.string.feedback_target_refused)
        }

        SshTargetException.Kind.Closed -> {
            Feedback(
                R.string.feedback_app_title,
                R.string.feedback_app_error,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }
    }

fun sshFileFeedback(failure: SshFileException): Feedback =
    when (failure) {
        is SshFileException.Changed -> {
            Feedback(
                R.string.feedback_config_title,
                R.string.feedback_config_changed,
                actions = listOf(FeedbackAction.EditConfig),
            )
        }

        is SshFileException.NotEditable -> {
            Feedback(
                R.string.feedback_config_title,
                R.string.feedback_config_not_editable,
                actions = listOf(FeedbackAction.EditConfig),
            )
        }

        is SshFileException.InvalidName, is SshFileException.InvalidContent -> {
            Feedback(R.string.feedback_config_title, R.string.feedback_value_refused)
        }

        is SshFileException.TooLarge -> {
            Feedback(R.string.feedback_config_title, R.string.feedback_file_too_large)
        }

        is SshFileException.Unsafe -> {
            Feedback(R.string.feedback_files_title, R.string.feedback_ssh_folder_unsafe)
        }

        is SshFileException.Io, is SshFileException.Unsupported -> {
            Feedback(
                R.string.feedback_files_title,
                R.string.feedback_storage_failed,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }
    }

fun profileFileFeedback(failure: SshProfileException): Feedback =
    when (failure) {
        is SshProfileException.BadFile -> {
            Feedback(R.string.feedback_profile_title, R.string.feedback_profile_bad_file)
        }

        is SshProfileException.Invalid -> {
            Feedback(R.string.feedback_profile_title, R.string.feedback_profile_invalid)
        }

        is SshProfileException.TooLarge -> {
            Feedback(R.string.feedback_profile_title, R.string.feedback_file_too_large)
        }

        is SshProfileException.Random, is SshProfileException.Io, is SshProfileException.Unsupported -> {
            Feedback(
                R.string.feedback_profile_title,
                R.string.feedback_storage_failed,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }
    }

fun keyVaultFeedback(failure: KeyVaultException): Feedback =
    when (failure.kind) {
        KeyVaultException.Kind.InvalidName -> {
            Feedback(R.string.feedback_key_title, R.string.feedback_key_name_invalid)
        }

        KeyVaultException.Kind.TooLarge -> {
            Feedback(R.string.feedback_key_title, R.string.feedback_file_too_large)
        }

        KeyVaultException.Kind.BadFormat, KeyVaultException.Kind.Unauthentic -> {
            Feedback(R.string.feedback_key_title, R.string.feedback_key_damaged)
        }

        KeyVaultException.Kind.KeyMissing, KeyVaultException.Kind.KeyInvalidated -> {
            Feedback(R.string.feedback_key_title, R.string.feedback_key_lost)
        }

        KeyVaultException.Kind.Keystore, KeyVaultException.Kind.Storage -> {
            Feedback(
                R.string.feedback_key_title,
                R.string.feedback_storage_failed,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }
    }

fun keyMakeFeedback(failure: SshKeyException): Feedback =
    when (failure) {
        is SshKeyException.InvalidComment -> {
            Feedback(R.string.feedback_key_title, R.string.feedback_key_comment_invalid)
        }

        is SshKeyException.Random -> {
            Feedback(
                R.string.feedback_key_title,
                R.string.feedback_storage_failed,
                actions = listOf(FeedbackAction.TryAgain),
            )
        }
    }

fun keyImportFeedback(failure: SshKeyImportException): Feedback =
    when (failure.kind) {
        SshKeyImportException.Kind.Empty -> {
            Feedback(R.string.feedback_key_title, R.string.feedback_key_file_empty)
        }

        SshKeyImportException.Kind.NotText -> {
            Feedback(R.string.feedback_key_title, R.string.feedback_key_file_not_text)
        }

        SshKeyImportException.Kind.Unsupported -> {
            Feedback(R.string.feedback_key_title, R.string.feedback_key_file_putty)
        }
    }

/** The file picker's stream failed while a key file was read. */
@Suppress("UNUSED_PARAMETER")
fun keyFileReadFeedback(failure: IOException): Feedback =
    Feedback(
        R.string.feedback_key_title,
        R.string.feedback_key_file_unreadable,
        actions = listOf(FeedbackAction.TryAgain),
    )

/** A key name was being deleted: make, import or save once the delete ended. */
fun keyNameBusyFeedback(failure: KeyNameBusyException): Feedback =
    Feedback(
        R.string.feedback_key_title,
        R.string.feedback_key_name_busy,
        args = listOf(failure.name),
        actions = listOf(FeedbackAction.TryAgain),
    )
