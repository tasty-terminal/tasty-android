package dev.tasty.android.ui.remote

import dev.tasty.android.remote.files.DecodeExcess
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.LinkTarget
import dev.tasty.android.remote.files.SftpSessionState
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.files.ViewerFailure
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import uniffi.tasty_net.SftpFailure

/*
 * The feedback of Explorer and the image viewer: their faults, bands and viewer failures as words
 * and buttons. Only conversion lives here: each `when` lists every variant without `else`, so a
 * variant a later version adds stops the build until it is placed.
 */

/** What takes Explorer's listing's place for [fault], or null for one that shows nothing. */
fun explorerFeedback(
    fault: ExplorerFault,
    place: FeedbackPlace,
): Feedback? =
    when (fault) {
        is ExplorerFault.Open -> openFeedback(fault.failure, place)
        is ExplorerFault.Folder -> sessionFileFeedback(fault.failure, fault.session, place)
        is ExplorerFault.Background -> backgroundFeedback()
        is ExplorerFault.NoNetwork -> noNetworkFeedback(fault.back)
        is ExplorerFault.NetworkChanged -> networkChangedFeedback()
    }

/** What takes the image's place for [fault] on the image [name], or null for one that shows nothing. */
fun imageFeedback(
    fault: ImageFault,
    name: String,
    place: FeedbackPlace,
): Feedback? =
    when (fault) {
        is ImageFault.Open -> openFeedback(fault.failure, place)
        is ImageFault.File -> viewerFeedback(fault.failure, name, place)
        is ImageFault.Background -> backgroundFeedback()
        is ImageFault.NoNetwork -> noNetworkFeedback(fault.back)
        is ImageFault.NetworkChanged -> networkChangedFeedback()
    }

/** A band of a tapped file over Explorer's listing; the user closes it. */
fun explorerBandFeedback(
    band: ExplorerBand,
    place: FeedbackPlace,
): Feedback =
    when (band) {
        is ExplorerBand.Unsupported -> {
            Feedback(FeedbackTone.Info, body = words(R.string.explorer_unsupported_band, band.name), closable = true)
        }

        is ExplorerBand.TooLarge -> {
            val body =
                words(
                    sizeOverBody(band.limit),
                    band.name,
                    FileValues.size(band.size),
                    FileValues.size(band.limit.hard),
                )
            failed(words(R.string.size_over_title), body).copy(closable = true)
        }

        is ExplorerBand.FileFailed -> {
            (sessionFileFeedback(band.failure, SftpSessionState.Open, place) ?: lostFeedback()).copy(closable = true)
        }
    }

/**
 * The feedback of a viewer failure on the file [name], or null for one with no screen: a declined
 * size question, or a session the app closed.
 */
fun viewerFeedback(
    failure: ViewerFailure,
    name: String,
    place: FeedbackPlace,
): Feedback? =
    when (failure) {
        is ViewerFailure.TooLarge -> {
            val body =
                words(
                    sizeOverBody(failure.limit),
                    name,
                    FileValues.size(failure.size),
                    FileValues.size(failure.limit.hard),
                )
            failed(words(R.string.size_over_title), body)
        }

        is ViewerFailure.ConfirmDeclined -> {
            null
        }

        is ViewerFailure.GrewTooLarge -> {
            val body = words(recvOverBody(failure.limit), FileValues.size(failure.limit.hard))
            failed(words(R.string.recv_over_title), body)
        }

        // The device cannot hold what the file needs; the words of an image too large to show.
        is ViewerFailure.OutOfMemory -> {
            failed(words(R.string.image_too_big_title))
        }

        is ViewerFailure.DecodeTooLarge -> {
            failed(words(R.string.image_too_big_title), decodeLimitBody(failure))
        }

        is ViewerFailure.DecodeFailed -> {
            val extension = FileFormat.extensionOf(name) ?: failure.format.extensions.first()
            failed(words(R.string.image_decode_failed_title), words(R.string.image_decode_failed_body, extension))
        }

        is ViewerFailure.Unsupported -> {
            Feedback(FeedbackTone.Info, body = words(R.string.explorer_unsupported_band, name))
        }

        is ViewerFailure.File -> {
            sessionFileFeedback(failure.failure, failure.session, place)
        }

        is ViewerFailure.Closed -> {
            null
        }
    }

/** Whether [limit] is a document's: its words say document, any other's say image. */
private fun isDocument(limit: SizeLimit) = limit == SizeLimit.DOCUMENT

/** The words of a file over the hard size of [limit], before it is received. */
internal fun sizeOverBody(limit: SizeLimit): Int =
    if (isDocument(limit)) R.string.size_over_body_doc else R.string.size_over_body_image

/** The words of a file over the confirm size of [limit], asked before it is received. */
internal fun sizeConfirmBody(limit: SizeLimit): Int =
    if (isDocument(limit)) R.string.size_confirm_body_doc else R.string.size_confirm_body_image

/** The words of a file that passed the hard size of [limit] while it was received. */
private fun recvOverBody(limit: SizeLimit): Int =
    if (isDocument(limit)) R.string.recv_over_body_doc else R.string.recv_over_body_image

/** The limit an image passed, with its size; none for memory, whose size may not be known. */
private fun decodeLimitBody(failure: ViewerFailure.DecodeTooLarge): Words? =
    when (failure.excess) {
        DecodeExcess.Side -> {
            words(R.string.image_too_big_side, failure.width, failure.height, failure.limit.side)
        }

        DecodeExcess.Pixels -> {
            words(R.string.image_too_big_pixels, failure.width, failure.height, failure.limit.pixels / MEGA)
        }

        DecodeExcess.Memory -> {
            null
        }
    }

private const val MEGA = 1_000_000L

/**
 * A failed SFTP call of a file screen. A session the library closed ([SftpFailure.AlreadyClosed],
 * which the app's own close never gives) is a lost SFTP connection with Reconnect, though the
 * common SFTP feedback shows nothing for it; the rest is the common SFTP feedback.
 */
fun sessionFileFeedback(
    failure: SftpFailure,
    session: SftpSessionState,
    place: FeedbackPlace,
): Feedback? =
    when (session) {
        SftpSessionState.Lost -> fileFeedback(failure, place) ?: lostFeedback()
        SftpSessionState.MaybeLost, SftpSessionState.Open, SftpSessionState.NotOpened -> fileFeedback(failure, place)
    }

/** The SFTP connection was lost; Reconnect opens a new one. */
fun lostFeedback(): Feedback = failed(words(R.string.file_lost), actions = listOf(FeedbackAction.Reconnect))

/** Closed in the background: it opens again on return, so there is no button. */
fun backgroundFeedback(): Feedback =
    Feedback(FeedbackTone.Info, words(R.string.conn_reopenable_title), words(R.string.conn_background_body))

/** Closed for want of a network; Reconnect is offered and waits for a network until [back]. */
fun noNetworkFeedback(back: Boolean): Feedback =
    if (back) {
        Feedback(
            FeedbackTone.Info,
            words(R.string.conn_reopenable_title),
            words(R.string.conn_network_back_body),
            actions = listOf(FeedbackAction.Reconnect),
        )
    } else {
        Feedback(
            FeedbackTone.Warning,
            words(R.string.conn_no_network_title),
            words(R.string.conn_no_network_closed),
            actions = listOf(FeedbackAction.Reconnect),
        )
    }

fun networkChangedFeedback(): Feedback =
    Feedback(
        FeedbackTone.Warning,
        words(R.string.conn_network_changed_title),
        actions = listOf(FeedbackAction.Reconnect),
    )

/** Why a row of Explorer cannot be opened, or null for one that can. */
fun closedRowReason(
    shown: ShownEntry,
    place: FeedbackPlace,
): Words? {
    if (shown.entry.nameReplaced) return words(R.string.explorer_name_not_utf8)
    return when (val link = shown.link) {
        is LinkTarget.Broken -> words(R.string.explorer_link_broken, link.target.orEmpty())

        is LinkTarget.Denied -> words(R.string.explorer_link_denied)

        // The failure's own words, such as no answer in time.
        is LinkTarget.Failed -> viewerFeedback(link.failure, "", place)?.let { it.title ?: it.body }

        is LinkTarget.Folder, is LinkTarget.File, is LinkTarget.Other, null -> null
    }
}
