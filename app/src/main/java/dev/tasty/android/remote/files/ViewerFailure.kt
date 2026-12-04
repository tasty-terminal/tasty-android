package dev.tasty.android.remote.files

import dev.tasty.android.core.ImageDecodeException
import dev.tasty.android.core.ImageExcess
import dev.tasty.android.net.CloseReason
import uniffi.tasty_net.SftpFailure

/**
 * Why a viewer shows no file, as a value of the remote files branch: no wording here. The screen
 * turns each into its text and buttons.
 *
 * A failed SFTP call keeps the library's failure as it came ([File]): its text and buttons are the
 * ones every SFTP screen shows (`fileFeedback`), and [File.session] adds whether the SFTP session
 * ended. The other values come after the SFTP calls succeeded: a size limit, the decoder, or a
 * format with no viewer.
 *
 * Only conversions live in this file: every `when` over a library type names each variant (no
 * `else`), so a variant a later version adds stops the build until it is placed.
 */
sealed interface ViewerFailure {
    /** The size the server stated is past the hard limit; nothing was received. */
    data class TooLarge(
        val size: ULong,
        val limit: SizeLimit,
    ) : ViewerFailure

    /**
     * The size the server stated is over the confirm size and within the hard limit; the screen
     * showed it and the user declined, so nothing was received.
     */
    data class ConfirmDeclined(
        val size: ULong,
        val limit: SizeLimit,
    ) : ViewerFailure

    /** The bytes counted while receiving went past the hard limit; receiving stopped. */
    data class GrewTooLarge(
        val counted: Long,
        val limit: SizeLimit,
    ) : ViewerFailure

    /**
     * The decoder read [width] × [height] pixels, past [limit] by [excess]; no pixel was made. With
     * [DecodeExcess.Memory] the size is 0 × 0 when the decoder ran out of its memory before it read
     * the size.
     */
    data class DecodeTooLarge(
        val width: Long,
        val height: Long,
        val excess: DecodeExcess,
        val limit: DecodeLimit,
    ) : ViewerFailure

    /**
     * The app could not hold the file's bytes in its memory: receiving stopped after [counted]
     * bytes, within [limit]. A device with a small app heap cannot show a file this large.
     */
    data class OutOfMemory(
        val counted: Long,
        val limit: SizeLimit,
    ) : ViewerFailure

    /** The format is in the table but the decoder could not read this file. */
    data class DecodeFailed(
        val format: FileFormat,
    ) : ViewerFailure

    /** No viewer opens the file; [format] is null for a name the table does not know. */
    data class Unsupported(
        val format: FileFormat?,
    ) : ViewerFailure

    /** An SFTP call failed. */
    data class File(
        val failure: SftpFailure,
        val session: SftpSessionState,
    ) : ViewerFailure

    /** The app closed the session or the reader; the owner was told why, so there is no error. */
    data class Closed(
        val reason: CloseReason,
    ) : ViewerFailure
}

/**
 * What the size check before receiving ([SizeLimit.before]) leaves the viewer with when nothing is
 * to be received: a size past the hard limit, or a size to confirm that the user declined
 * ([confirmed] false; it is read for that verdict only). Null when the file is to be received.
 */
fun viewerFailure(
    verdict: SizeVerdict,
    limit: SizeLimit,
    confirmed: Boolean,
): ViewerFailure? =
    when (verdict) {
        is SizeVerdict.Open -> null
        SizeVerdict.Unknown -> null
        is SizeVerdict.TooLarge -> ViewerFailure.TooLarge(verdict.size, limit)
        is SizeVerdict.Confirm -> if (confirmed) null else ViewerFailure.ConfirmDeclined(verdict.size, limit)
    }

/** What a failed SFTP call says of its session. */
enum class SftpSessionState {
    /**
     * The session ended: show that the SFTP connection was lost and offer to open it again, which
     * reads the current folder again.
     */
    Lost,

    /**
     * A failure of this side with no server code: it can be the end of the session (the library's
     * own limits end it) or a bad argument, which cannot be told apart. Show the failure as it came
     * and offer to open again, without saying that the SSH session ended.
     */
    MaybeLost,

    /** The session is still there; the call failed for its own reason. */
    Open,

    /** A failure of opening the session (or the open was cancelled); the session never was. */
    NotOpened,
}

/**
 * What [failure] says of its SFTP session. A session the app closed gives a closed result, not a
 * failure, so [SftpFailure.AlreadyClosed] here means that the library closed it.
 */
fun sftpSessionState(failure: SftpFailure): SftpSessionState =
    when (failure) {
        is SftpFailure.SessionLost -> SftpSessionState.Lost
        is SftpFailure.ChannelTimeout -> SftpSessionState.Lost
        is SftpFailure.AlreadyClosed -> SftpSessionState.Lost
        is SftpFailure.Other -> if (failure.code == null) SftpSessionState.MaybeLost else SftpSessionState.Open
        is SftpFailure.PermissionDenied -> SftpSessionState.Open
        is SftpFailure.NotFound -> SftpSessionState.Open
        is SftpFailure.Timeout -> SftpSessionState.Open
        is SftpFailure.SubsystemUnavailable -> SftpSessionState.NotOpened
        is SftpFailure.EndedBeforeSftp -> SftpSessionState.NotOpened
        is SftpFailure.Cancelled -> SftpSessionState.NotOpened
        is SftpFailure.Ssh -> SftpSessionState.NotOpened
        is SftpFailure.UnknownSshTarget -> SftpSessionState.NotOpened
        is SftpFailure.NoSshSetup -> SftpSessionState.NotOpened
    }

/** The viewer failure of a failed SFTP call. */
fun viewerFailure(failure: SftpFailure): ViewerFailure = ViewerFailure.File(failure, sftpSessionState(failure))

/** The viewer failure of an image whose size [verdict] refused. */
fun viewerFailure(
    verdict: DecodeVerdict.TooLarge,
    width: Long,
    height: Long,
    limit: DecodeLimit,
): ViewerFailure = ViewerFailure.DecodeTooLarge(width, height, verdict.excess, limit)

/**
 * What a link's target is when `stat` through the link failed with [failure]: a target that does
 * not exist is a broken link, one the user may not look at is denied, any other failure is shown as
 * it came. [target] is the link's text, when known.
 */
fun linkTarget(
    failure: SftpFailure,
    target: String?,
): LinkTarget =
    when (failure) {
        is SftpFailure.NotFound -> LinkTarget.Broken(target)
        is SftpFailure.PermissionDenied -> LinkTarget.Denied(target)
        is SftpFailure.SessionLost -> LinkTarget.Failed(target, viewerFailure(failure))
        is SftpFailure.ChannelTimeout -> LinkTarget.Failed(target, viewerFailure(failure))
        is SftpFailure.AlreadyClosed -> LinkTarget.Failed(target, viewerFailure(failure))
        is SftpFailure.Other -> LinkTarget.Failed(target, viewerFailure(failure))
        is SftpFailure.Timeout -> LinkTarget.Failed(target, viewerFailure(failure))
        is SftpFailure.SubsystemUnavailable -> LinkTarget.Failed(target, viewerFailure(failure))
        is SftpFailure.EndedBeforeSftp -> LinkTarget.Failed(target, viewerFailure(failure))
        is SftpFailure.Cancelled -> LinkTarget.Failed(target, viewerFailure(failure))
        is SftpFailure.Ssh -> LinkTarget.Failed(target, viewerFailure(failure))
        is SftpFailure.UnknownSshTarget -> LinkTarget.Failed(target, viewerFailure(failure))
        is SftpFailure.NoSshSetup -> LinkTarget.Failed(target, viewerFailure(failure))
    }

/** The viewer failure of the app's decoder, for an image of [format] decoded within [limit]. */
fun viewerFailure(
    failure: ImageDecodeException,
    format: FileFormat,
    limit: DecodeLimit,
): ViewerFailure =
    when (failure) {
        is ImageDecodeException.TooLarge -> {
            val excess = decodeExcess(failure.excess)
            ViewerFailure.DecodeTooLarge(failure.width.toLong(), failure.height.toLong(), excess, limit)
        }

        is ImageDecodeException.Unreadable -> {
            ViewerFailure.DecodeFailed(format)
        }
    }

/** The limit the app's decoder named. */
fun decodeExcess(excess: ImageExcess): DecodeExcess =
    when (excess) {
        ImageExcess.SIDE -> DecodeExcess.Side
        ImageExcess.PIXELS -> DecodeExcess.Pixels
        ImageExcess.MEMORY -> DecodeExcess.Memory
    }
