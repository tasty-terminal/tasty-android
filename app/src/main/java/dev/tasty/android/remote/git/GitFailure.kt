package dev.tasty.android.remote.git

import dev.tasty.android.net.AppStopReason
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.ExecEnd
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.SshCause
import dev.tasty.android.net.StopReason
import dev.tasty.android.net.sshCause
import uniffi.tasty_net.ExecFailure
import uniffi.tasty_net.ExecStreamKind
import uniffi.tasty_net.ExitRecord
import java.time.Duration

/**
 * Why a Git command gave no result to show, as a value of the Git branch: no wording here. The
 * screen turns each into its text and buttons. Every `when` over a library or app type below names
 * each variant (no `else`), so a new variant does not compile until it is placed.
 */
sealed interface GitFault {
    /** The SSH connection failed; the screen shows [cause] as every SSH screen does. */
    data class Connection(
        val cause: SshCause,
    ) : GitFault

    /**
     * The open failed before SSH: the app's entry, its SSH files, the profile or its
     * registration. The app boundary screens place [failure].
     */
    data class Open(
        val failure: OpenFailure,
    ) : GitFault

    /** The attempt stopped without a failure (the user, the background, the network, a change). */
    data class Stopped(
        val reason: StopReason,
    ) : GitFault

    /** The app closed the command's handle before its end (the background, the network). */
    data class Closed(
        val reason: CloseReason,
    ) : GitFault

    /** The app stopped the command: the user cancelled it, or it ran past the app's time limit. */
    data class AppStopped(
        val reason: AppStopReason,
    ) : GitFault

    /** The library could not run the command or lost it; [kind] says how. */
    data class Command(
        val kind: CommandFailure,
        /** The stream for [CommandFailure.BufferFull]. */
        val stream: ExecStreamKind? = null,
        /** The idle time for [CommandFailure.ChannelIdle]. */
        val idle: Duration? = null,
        /** The library's text for [CommandFailure.Other] and [CommandFailure.StdinClosed]. */
        val detail: String? = null,
    ) : GitFault

    /** A signal ended the command on the remote. */
    data class Signal(
        val name: String,
        val coreDumped: Boolean,
        /** The server's message: the remote's text. */
        val message: String,
    ) : GitFault

    /** The SSH session ended before the command did. */
    data object SessionLost : GitFault

    /** The server closed the channel without an exit status. */
    data object NoStatus : GitFault

    /** The system `ssh` exited with 255 (not the app's backend; kept for completeness). */
    data class Ambiguous255(
        val stderrTail: String,
    ) : GitFault

    /** Git (or the shell) exited with [code], for no reason the app places further. */
    data class Exit(
        val code: Long,
    ) : GitFault

    /** Git refused the path or the repository. */
    data class Repository(
        val reason: RepoRefusal,
    ) : GitFault

    /** The view cannot run, from the probe, the version or the shell. */
    data class Unavailable(
        val reason: UnavailableReason,
    ) : GitFault

    /** A value (the path) cannot be passed through the shell. */
    data class Refused(
        val rejection: Rejection,
    ) : GitFault

    /** Git's output did not have the form the reader knows. */
    data class Unreadable(
        val what: String,
    ) : GitFault

    /** The diff is a combined one (a path in a merge), which the diff lines cannot show. */
    data object CombinedDiff : GitFault

    /** This Git cannot list worktrees, also without `-z`. */
    data object WorktreesUnsupported : GitFault
}

/** How the library failed a command, besides SSH. */
enum class CommandFailure {
    /** The command was empty: a defect of the app. */
    EmptyCommand,

    /** The app read too slowly and the library's buffer of a stream filled. */
    BufferFull,

    /** The library's own deadline passed (the app sets none, so this is a defect). */
    LibraryDeadline,

    /** The command was cancelled, with no stop of the app's recorded. */
    Cancelled,

    /** The channel carried nothing for the configured `ChannelTimeout`. */
    ChannelIdle,

    /** The command's input was closed. */
    StdinClosed,

    /** The profile's registration was gone when the command started. */
    UnknownTarget,

    /** The app's entry has no SSH. */
    NoSetup,

    /** The command's handle was already taken. */
    AlreadyClosed,

    /** A failure this version of the library does not name. */
    Other,
}

/** The Git branch of an exec failure. */
fun gitFault(failure: ExecFailure): GitFault =
    when (failure) {
        is ExecFailure.Ssh -> GitFault.Connection(sshCause(failure.failure))
        is ExecFailure.EmptyCommand -> GitFault.Command(CommandFailure.EmptyCommand)
        is ExecFailure.OutputLimitExceeded -> GitFault.Command(CommandFailure.BufferFull, stream = failure.stream)
        is ExecFailure.TimedOut -> GitFault.Command(CommandFailure.LibraryDeadline)
        is ExecFailure.Cancelled -> GitFault.Command(CommandFailure.Cancelled)
        is ExecFailure.ChannelTimeout -> GitFault.Command(CommandFailure.ChannelIdle, idle = failure.idle)
        is ExecFailure.StdinClosed -> GitFault.Command(CommandFailure.StdinClosed, detail = failure.detail)
        is ExecFailure.UnknownSshTarget -> GitFault.Command(CommandFailure.UnknownTarget)
        is ExecFailure.NoSshSetup -> GitFault.Command(CommandFailure.NoSetup)
        is ExecFailure.AlreadyClosed -> GitFault.Command(CommandFailure.AlreadyClosed)
        is ExecFailure.Other -> GitFault.Command(CommandFailure.Other, detail = failure.detail)
    }

/** The Git branch of an exit record, or null for exit status 0. */
fun gitFault(exit: ExitRecord): GitFault? =
    when (exit) {
        is ExitRecord.Code -> if (exit.code == 0u) null else GitFault.Exit(exit.code.toLong())
        is ExitRecord.Signal -> GitFault.Signal(exit.name, exit.coreDumped, exit.message)
        is ExitRecord.Ambiguous255 -> GitFault.Ambiguous255(exit.stderrTail)
        is ExitRecord.SessionLost -> GitFault.SessionLost
        is ExitRecord.NoStatus -> GitFault.NoStatus
    }

/** The Git branch of a failed open: SSH and exec failures here, the app boundary passed on. */
fun gitFault(failure: OpenFailure): GitFault =
    when (failure) {
        is OpenFailure.Ssh -> GitFault.Connection(failure.cause)
        is OpenFailure.Exec -> gitFault(failure.failure)
        is OpenFailure.Sftp -> GitFault.Open(failure)
        is OpenFailure.Setup -> GitFault.Open(failure)
        is OpenFailure.Files -> GitFault.Open(failure)
        is OpenFailure.Target -> GitFault.Open(failure)
        is OpenFailure.ProfileStore -> GitFault.Open(failure)
        is OpenFailure.ProfileMissing -> GitFault.Open(failure)
        is OpenFailure.NoSignals -> GitFault.Open(failure)
    }

/** The exit code of a finished command, or null when it did not exit with one. */
fun exitCode(output: RunOutput): Long? = ((output.end as? ExecEnd.Exit)?.status as? ExitRecord.Code)?.code?.toLong()

/**
 * The fault of a finished command, or null when its output is a result: an exit with 0, or a
 * cut at the display limit, by the app's stop or by the library's end ([stdoutOverran]). A command
 * that ended before the app's stop keeps its own end; a cancel the app made is told as the app's
 * stop.
 */
fun gitFault(output: RunOutput): GitFault? {
    output.closed?.let { return GitFault.Closed(it) }
    val stop = output.appStop
    if (stop == AppStopReason.DisplayLimit && output.stdoutCut) return null
    val end = output.end
    if (output.stdoutCut && end is ExecEnd.Failed && stdoutOverran(end.failure)) return null
    return when (end) {
        null -> {
            stop?.let { GitFault.AppStopped(it) } ?: GitFault.NoStatus
        }

        is ExecEnd.Exit -> {
            gitFault(end.status)
        }

        is ExecEnd.Failed -> {
            val cancelledByApp = end.failure is ExecFailure.Cancelled && stop != null
            if (cancelledByApp) GitFault.AppStopped(stop) else gitFault(end.failure)
        }
    }
}

/** The Git branch of a stopped attempt. */
fun gitFault(reason: StopReason): GitFault = GitFault.Stopped(reason)
