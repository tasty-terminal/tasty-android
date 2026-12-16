package dev.tasty.android.ui.remote

import android.view.ViewGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.Viewer
import dev.tasty.android.remote.files.ViewerDispatch
import dev.tasty.android.remote.viewer.DocDrawn
import dev.tasty.android.remote.viewer.DocFrame
import dev.tasty.android.remote.viewer.DocListener
import dev.tasty.android.remote.viewer.DocLoadLimit
import dev.tasty.android.ui.parts.Band
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.SurfaceFrame
import dev.tasty.android.ui.parts.lineStyle
import io.github.tasty_terminal.tasty.R
import dev.tasty.android.ui.TastyTokens as T

/**
 * The document viewer of [file] in [state]: the head (the host, and the path under it),
 * the bands, and the document ([document]) or what takes its place. The bands sit under the title
 * row over the document, blocked first, then emptied; each closes ([onCloseBlocked],
 * [onCloseEmptied]), then its connection ([onCloseConnection], its buttons [onConnectionAction])
 * and last the result of a link ([onCloseLinkResult]). Together they take at most half of the
 * height under the head and scroll there past that, so half of the document stays in view. Cancel
 * while the document is received closes the viewer (the Cancel action).
 * An HTML or SVG document paints its own ground, so an edge shows whether the viewer is [focused].
 */
@Composable
fun DocViewerContent(
    file: ViewerFile,
    state: DocViewerState,
    place: FeedbackPlace,
    maybeLost: Boolean,
    onAction: (FeedbackAction) -> Unit,
    onCloseBlocked: () -> Unit,
    onCloseEmptied: () -> Unit,
    onCloseLinkResult: () -> Unit = {},
    onCloseConnection: () -> Unit = {},
    onConnectionAction: (FeedbackAction) -> Unit = {},
    focused: Boolean = true,
    document: @Composable (DocDrawn) -> Unit,
) {
    val body = state.body
    val format = (ViewerDispatch.viewerOf(file.name) as? Viewer.Document)?.format
    SurfaceFrame(place.alias, file.path, focused, edge = format != FileFormat.Markdown) {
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
                BandsOverDocument(
                    bands = {
                        DocBandsShown(state.bands, onCloseBlocked, onCloseEmptied)
                        state.connection?.let { connection ->
                            DocConnectionBand(
                                connection,
                                state.noNetwork,
                                file.name,
                                place,
                                onConnectionAction,
                                onCloseConnection,
                            )
                        }
                        state.linkResult?.let { LinkResultBand(it, place, onCloseLinkResult) }
                    },
                    document = { document(body.drawn) },
                )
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

/** [bands] over [document]: at most half of the height, where they scroll past that, and the document the rest. */
@Composable
private fun BandsOverDocument(
    bands: @Composable ColumnScope.() -> Unit,
    document: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val most = maxHeight / 2
        Column(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = most).verticalScroll(rememberScrollState()),
                content = bands,
            )
            Box(Modifier.weight(1f).fillMaxWidth()) { document() }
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
 * The shown document [drawn] in the frame [surface] keeps for it: the document stays as it is while
 * another tab shows. Its ground shows whether the viewer is [focused].
 */
@Composable
fun KeptDocFrame(
    surface: ViewerSurface,
    drawn: DocDrawn,
    focused: Boolean,
    modifier: Modifier = Modifier,
) {
    key(drawn) {
        AndroidView(
            factory = {
                surface.frameOf(drawn).view.also { view ->
                    // The place it was last shown at may still hold it.
                    (view.parent as? ViewGroup)?.removeView(view)
                }
            },
            update = { surface.frameOf(drawn).focused = focused },
            modifier = modifier.fillMaxSize(),
        )
    }
}

/**
 * The shown document [drawn] in a [DocFrame] of its own that answers to [listener]. Its ground
 * shows whether the viewer is [focused].
 */
@Composable
fun DocFrameView(
    drawn: DocDrawn,
    listener: DocListener,
    modifier: Modifier = Modifier,
    focused: Boolean = true,
) {
    val context = LocalContext.current
    key(drawn) {
        val frame = remember { DocFrame(context, listener) }
        DisposableEffect(frame) { onDispose { frame.close() } }
        AndroidView(
            factory = { frame.view.also { frame.show(drawn.page) } },
            update = { frame.focused = focused },
            modifier = modifier.fillMaxSize(),
        )
    }
}
