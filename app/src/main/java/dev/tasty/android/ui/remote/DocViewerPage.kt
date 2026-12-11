package dev.tasty.android.ui.remote

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import dev.tasty.android.remote.viewer.DocDrawn
import dev.tasty.android.remote.viewer.DocEvent
import dev.tasty.android.remote.viewer.DocFrame
import dev.tasty.android.remote.viewer.DocListener
import dev.tasty.android.remote.viewer.DocLoadLimit
import dev.tasty.android.remote.viewer.DocReply
import dev.tasty.android.remote.viewer.DocResource
import dev.tasty.android.ui.parts.Band
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.lineStyle
import io.github.tasty_terminal.tasty.R
import dev.tasty.android.ui.TastyTokens as T

/**
 * The document viewer of [file] in [state]: the title row (the name, and the path under it),
 * the bands, and the document ([document]) or what takes its place. The bands sit under the title
 * row over the document, blocked first, then emptied; each closes ([onCloseBlocked],
 * [onCloseEmptied]). Cancel and Back close the viewer ([onBack] and the Cancel action).
 */
@Composable
fun DocViewerContent(
    file: ViewerFile,
    state: DocViewerState,
    place: FeedbackPlace,
    maybeLost: Boolean,
    onBack: () -> Unit,
    onAction: (FeedbackAction) -> Unit,
    onCloseBlocked: () -> Unit,
    onCloseEmptied: () -> Unit,
    document: @Composable (DocDrawn) -> Unit,
) {
    val body = state.body
    PageFrame(file.name, onBack, sub = file.path, subIsPath = true) {
        val receiving = body is DocBody.Receiving
        if (state.noNetwork && receiving) {
            FeedbackBand(
                Feedback(
                    FeedbackTone.Warning,
                    words(R.string.conn_no_network_title),
                    words(R.string.conn_no_network_wait),
                ),
                onAction = {},
            )
        }
        if (maybeLost && receiving) {
            FeedbackBand(Feedback(FeedbackTone.Warning, body = words(R.string.conn_maybe_lost_band)), onAction = {})
        }
        when (body) {
            is DocBody.Receiving -> {
                ReceivingBlock(body.received, body.size, onAction)
            }

            is DocBody.Queued -> {
                OpeningBlock(
                    queued = true,
                    ahead = body.ahead?.let { queuedWords(it) },
                    alias = place.alias,
                    onAction = onAction,
                )
            }

            is DocBody.Shown -> {
                DocBandsShown(state.bands, onCloseBlocked, onCloseEmptied)
                document(body.drawn)
            }

            is DocBody.Failed -> {
                val fault = body.fault
                docFeedback(fault, file.name, place)?.let { feedback ->
                    FeedbackReplace(
                        feedback,
                        onAction = onAction,
                        enabled = { action ->
                            action != FeedbackAction.Reconnect || fault != DocFault.NoNetwork(back = false)
                        },
                    )
                }
            }
        }
    }
}

/** The blocked band with each kind on its own line, then the emptied band, as [bands] shows them. */
@Composable
private fun DocBandsShown(
    bands: DocBands,
    onCloseBlocked: () -> Unit,
    onCloseEmptied: () -> Unit,
) {
    val kinds = bands.blockedShown
    if (kinds.isNotEmpty()) {
        Band(
            tone = FeedbackTone.Warning,
            title = stringResource(R.string.doc_blocked_title),
            text = stringResource(R.string.doc_blocked_body),
            detail = {
                Column(Modifier.fillMaxWidth()) {
                    for (kind in kinds) {
                        Text(stringResource(blockedLine(kind)), style = lineStyle(T.fontSizeBody, T.textSecondary))
                    }
                }
            },
            onClose = onCloseBlocked,
        )
    }
    if (bands.emptiedShown) {
        val limit = DocLoadLimit.DOCUMENT
        Band(
            tone = FeedbackTone.Warning,
            title = stringResource(R.string.doc_emptied_title),
            text =
                pluralStringResource(
                    R.plurals.doc_emptied_body,
                    limit.files,
                    limit.files,
                    FileValues.size(limit.bytes),
                ),
            onClose = onCloseEmptied,
        )
    }
}

/**
 * The shown document [drawn] in a [DocFrame] of its own, which lives as long as this is on the
 * screen: the frame reads the document's resources through [model] and tells it what it saw. A
 * tapped link is not followed: the frame keeps the document.
 */
@Composable
fun DocFrameView(
    drawn: DocDrawn,
    model: DocViewerModel,
    modifier: Modifier = Modifier,
) {
    val listener =
        remember(model) {
            object : DocListener {
                override fun resource(resource: DocResource): DocReply = model.resource(resource)

                override fun linkTapped(url: String) {}

                override fun observed(event: DocEvent) = model.observed(event)
            }
        }
    DocFrameView(drawn, listener, modifier)
}

/** The shown document [drawn] in a [DocFrame] of its own that answers to [listener]. */
@Composable
fun DocFrameView(
    drawn: DocDrawn,
    listener: DocListener,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    key(drawn) {
        val frame = remember { DocFrame(context, listener) }
        DisposableEffect(frame) { onDispose { frame.close() } }
        AndroidView(
            factory = { frame.view.also { frame.show(drawn.page) } },
            modifier = modifier.fillMaxSize(),
        )
    }
}
