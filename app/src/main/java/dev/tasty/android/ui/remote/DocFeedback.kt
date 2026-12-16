package dev.tasty.android.ui.remote

import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.viewer.BlockedKind
import dev.tasty.android.remote.viewer.WebViewFailure
import io.github.tasty_terminal.tasty.R

/*
 * The feedback of the document viewer: its faults as words and buttons, and the words of the
 * kinds of its blocked band. Only conversion lives here: each `when` lists every variant without
 * `else`, so a variant a later version adds stops the build until it is placed.
 */

/** What takes the document's place for [fault] on the document [name], or null for one that shows nothing. */
fun docFeedback(
    fault: DocFault,
    name: String,
    place: FeedbackPlace,
): Feedback? =
    when (fault) {
        is DocFault.Open -> openFeedback(fault.failure, place)
        is DocFault.File -> viewerFeedback(fault.failure, name, place)
        is DocFault.Doc -> webViewFeedback(fault.failure, name)
        is DocFault.Background -> backgroundFeedback()
        is DocFault.NoNetwork -> noNetworkFeedback(fault.back)
        is DocFault.NetworkChanged -> networkChangedFeedback()
    }

/**
 * The feedback of a document the frame cannot show. A renderer that ended says nothing of the
 * document, as Android can end it to free memory, so Try again receives the document again.
 */
fun webViewFeedback(
    failure: WebViewFailure,
    name: String,
): Feedback =
    when (failure) {
        is WebViewFailure.DocFailed -> {
            val extension = FileFormat.extensionOf(name) ?: failure.format.extensions.first()
            failed(words(R.string.doc_failed_title), words(R.string.doc_failed_body, extension))
        }

        is WebViewFailure.RendererGone -> {
            failed(
                words(R.string.doc_failed_title),
                words(R.string.doc_renderer_gone_body),
                actions = listOf(FeedbackAction.TryAgain),
            )
        }
    }

/** The line of the blocked band that names [kind]. */
fun blockedLine(kind: BlockedKind): Int =
    when (kind) {
        BlockedKind.Web -> R.string.doc_blocked_web
        BlockedKind.Scheme -> R.string.doc_blocked_scheme
        BlockedKind.Outside -> R.string.doc_blocked_outside
        BlockedKind.Unverified -> R.string.doc_blocked_unverified
        BlockedKind.Type -> R.string.doc_blocked_type
        BlockedKind.Read -> R.string.doc_blocked_read
    }
