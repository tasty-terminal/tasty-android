package dev.tasty.android.ui.remote

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import dev.tasty.android.remote.files.SftpPath
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.files.Viewer
import dev.tasty.android.remote.files.ViewerDispatch
import dev.tasty.android.remote.viewer.DocLink
import dev.tasty.android.ui.ListPopup
import dev.tasty.android.ui.PopupItem
import dev.tasty.android.ui.parts.Band
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.Reason
import dev.tasty.android.ui.parts.ReasonTone
import dev.tasty.android.ui.parts.RemoteTextFold
import dev.tasty.android.ui.parts.lineStyle
import io.github.tasty_terminal.tasty.R
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpFileKindRecord
import dev.tasty.android.ui.TastyTokens as T

/** What the server said a linked path is. */
sealed interface LinkedPath {
    /** A file of the [size] given (null: none), or a special file, which is not [regular]. */
    data class File(
        val regular: Boolean,
        val size: ULong?,
    ) : LinkedPath

    data object Folder : LinkedPath

    /** It is not there, cannot be read, or the connection did not answer. */
    data object Unknown : LinkedPath

    companion object {
        fun of(
            kind: SftpFileKindRecord,
            size: ULong?,
        ): LinkedPath = if (kind == SftpFileKindRecord.DIR) Folder else File(kind == SftpFileKindRecord.FILE, size)
    }
}

/** What a link that needs the document's connection waits for while that opens again. */
enum class LinkWait {
    Opening,

    /** In line behind another connection. */
    Line,
    Network,
}

/**
 * A tapped link whose list is open. The list stays as it opened, whatever the connection does.
 * The link stays out of logs, so this is no data class.
 */
class TappedLink(
    /** The link as the document gives it. */
    val text: String,
    val link: DocLink,
    /** The path on the remote, for a link that is one. */
    val path: String?,
    /** What a [DocLink.Remote] is; null for any other link. */
    val linked: LinkedPath? = null,
    /** Whether the document's connection was there when the list opened. */
    val connected: Boolean = true,
    /** What was waited for when the list opened, for a link that could not be asked for. */
    val wait: LinkWait? = null,
) {
    /** Whether the link is a file a viewer opens. */
    val opens: Boolean
        get() {
            val file = linked as? LinkedPath.File ?: return false
            val name = path?.let(SftpPath::name) ?: return false
            return file.regular && ViewerDispatch.viewerOf(name) !is Viewer.None
        }
}

/** What came of a link: one band over the document, closed by the user or replaced by the next. */
sealed interface LinkResult {
    data object LinkCopied : LinkResult

    data object PathCopied : LinkResult

    /** The file is over the limit of its viewer. */
    data class TooLarge(
        val name: String,
        val size: ULong,
        val limit: SizeLimit,
    ) : LinkResult

    /** Asking what the link [text] is failed, and the document's connection is still there. */
    class Failed(
        val text: String,
        val failure: SftpFailure,
    ) : LinkResult
}

/** A row of a link's list. */
enum class LinkRow(
    @param:StringRes val label: Int,
) {
    GoToTarget(R.string.doc_link_go_target),
    GoToTop(R.string.doc_link_go_top),
    OpenInBrowser(R.string.doc_link_open_browser),
    OpenInApp(R.string.doc_link_open_app),
    Open(R.string.doc_link_open),
    ShowInExplorer(R.string.doc_link_show_explorer),
    OpenInExplorer(R.string.doc_link_open_explorer),
    CopyLink(R.string.doc_link_copy),
    CopyPath(R.string.doc_link_copy_path),
}

/** A row and whether it can run. A row that cannot stays in its place. */
data class LinkChoice(
    val row: LinkRow,
    val enabled: Boolean = true,
)

/**
 * The rows of [tapped] in order. [targets] are the ids of the document's elements, and [handled]
 * says whether the device has an app for the address.
 */
fun linkChoices(
    tapped: TappedLink,
    targets: Collection<String>,
    handled: Boolean,
): List<LinkChoice> {
    fun go(name: String?) =
        if (name == null) LinkChoice(LinkRow.GoToTop) else LinkChoice(LinkRow.GoToTarget, name in targets)

    val link = tapped.link
    val before =
        when (link) {
            is DocLink.Place -> {
                listOf(go(link.name))
            }

            is DocLink.Self -> {
                listOf(go(link.name), LinkChoice(LinkRow.ShowInExplorer, tapped.connected))
            }

            is DocLink.Web -> {
                listOf(LinkChoice(LinkRow.OpenInBrowser, handled))
            }

            is DocLink.App -> {
                listOf(LinkChoice(LinkRow.OpenInApp, handled))
            }

            is DocLink.Other -> {
                emptyList()
            }

            is DocLink.Remote -> {
                when (tapped.linked) {
                    is LinkedPath.File -> {
                        listOf(LinkChoice(LinkRow.Open, tapped.opens), LinkChoice(LinkRow.ShowInExplorer))
                    }

                    is LinkedPath.Folder -> {
                        listOf(LinkChoice(LinkRow.OpenInExplorer))
                    }

                    is LinkedPath.Unknown, null -> {
                        emptyList()
                    }
                }
            }
        }
    val copies = listOfNotNull(LinkRow.CopyLink, LinkRow.CopyPath.takeIf { tapped.path != null })
    return before + copies.map { LinkChoice(it) }
}

/**
 * The list a tapped link opens over the document; its title is the link as the document gives it.
 * Under it, for a link that waits for the connection to [alias], the words of that band's first line.
 */
@Composable
fun LinkList(
    tapped: TappedLink,
    alias: String,
    choices: List<LinkChoice>,
    onChoose: (LinkRow) -> Unit,
    onDismiss: () -> Unit,
) {
    val items =
        choices.map { choice ->
            PopupItem.Action(stringResource(choice.row.label), choice.enabled) { onChoose(choice.row) }
        }
    val sub =
        when (tapped.wait) {
            LinkWait.Opening -> words(R.string.conn_opening, alias)
            LinkWait.Line -> words(R.string.conn_queued_title)
            LinkWait.Network -> words(R.string.conn_no_network_title)
            null -> null
        }
    ListPopup(tapped.text, items, onDismiss, sub = sub?.text())
}

/** [LinkList] with the rows the device and the document allow now. */
@Composable
fun LinkListOf(
    tapped: TappedLink,
    alias: String,
    targets: Collection<String>,
    onChoose: (LinkRow) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val handled = remember(tapped) { linkIntent(tapped.link)?.resolveActivity(context.packageManager) != null }
    LinkList(tapped, alias, linkChoices(tapped, targets, handled), onChoose, onDismiss)
}

/** The band of [result] over the document. */
@Composable
fun LinkResultBand(
    result: LinkResult,
    place: FeedbackPlace,
    onClose: () -> Unit,
) {
    when (result) {
        is LinkResult.LinkCopied -> {
            Band(tone = FeedbackTone.Success, text = stringResource(R.string.doc_link_copied), onClose = onClose)
        }

        is LinkResult.PathCopied -> {
            Band(tone = FeedbackTone.Success, text = stringResource(R.string.doc_path_copied), onClose = onClose)
        }

        is LinkResult.TooLarge -> {
            val band = ExplorerBand.TooLarge(result.name, result.size, result.limit)
            FeedbackBand(explorerBandFeedback(band, place), onAction = {}, onClose = onClose)
        }

        is LinkResult.Failed -> {
            FeedbackBand(
                linkFailedFeedback(result, place),
                onAction = {},
                onClose = onClose,
                text = { LinkText(result.text) },
            )
        }
    }
}

/** The link [text] in a band, as the document gives it. */
@Composable
private fun LinkText(text: String) {
    Text(text, style = lineStyle(T.fontSizeBody, T.textSecondary, family = T.fontMono))
}

/**
 * The band of the shown document's [connection], its one place: the next state takes the place of
 * the last. While the connection opens, the band has a bar on its edge, Cancel and no close. With
 * [noNetwork] an opening waits for a network, and Reconnect cannot be used.
 */
@Composable
fun DocConnectionBand(
    connection: DocConnection,
    noNetwork: Boolean,
    name: String,
    place: FeedbackPlace,
    onAction: (FeedbackAction) -> Unit,
    onClose: () -> Unit,
) {
    val ahead = (connection as? DocConnection.Queued)?.ahead?.let { queuedWords(it) }
    val feedback = connectionBandFeedback(connection, noNetwork, ahead, name, place) ?: return
    val gone = connection as? DocConnection.Gone
    FeedbackBand(
        feedback,
        onAction,
        onClose = onClose,
        enabled = { action -> action != FeedbackAction.Reconnect || !noNetwork },
        text =
            gone?.let {
                {
                    Column(verticalArrangement = Arrangement.spacedBy(T.spaceSm)) {
                        LinkText(it.text)
                        if (noNetwork) Reason(stringResource(R.string.conn_no_network_title), tone = ReasonTone.Warning)
                    }
                }
            },
        rows = RemoteTextFold.ROWS_OVER_DOCUMENT,
        busy = connection.underWay,
    )
}

/**
 * The words and buttons of the band of [connection]; [ahead] names the connection in front of one
 * in line, when known. Null for a failure with nothing to say, which the viewer never shows.
 */
internal fun connectionBandFeedback(
    connection: DocConnection,
    noNetwork: Boolean,
    ahead: Words?,
    name: String,
    place: FeedbackPlace,
): Feedback? =
    when (connection) {
        is DocConnection.Gone -> {
            lostFeedback().copy(closable = true)
        }

        is DocConnection.Opening, is DocConnection.Queued -> {
            openingFeedback(connection is DocConnection.Queued, noNetwork, ahead, place)
        }

        is DocConnection.Opened -> {
            Feedback(FeedbackTone.Success, body = words(R.string.doc_link_reconnected), closable = true)
        }

        is DocConnection.Failed -> {
            docFeedback(connection.fault, name, place)?.copy(closable = true)
        }
    }

/** A connection being opened; a band puts the first action last, so Cancel keeps its place. */
private fun openingFeedback(
    queued: Boolean,
    noNetwork: Boolean,
    ahead: Words?,
    place: FeedbackPlace,
): Feedback {
    val cancel = listOf(FeedbackAction.Cancel)
    return when {
        noNetwork -> {
            val wait = words(R.string.conn_no_network_wait)
            Feedback(FeedbackTone.Warning, words(R.string.conn_no_network_title), wait, actions = cancel)
        }

        queued -> {
            val actions = if (ahead == null) cancel else cancel + FeedbackAction.CancelOther
            Feedback(FeedbackTone.Info, words(R.string.conn_queued_title), ahead, actions = actions)
        }

        else -> {
            Feedback(FeedbackTone.Info, words(R.string.conn_opening, place.alias), actions = cancel)
        }
    }
}

/**
 * The words of a link that could not be followed: the failure's title. It has no button: the
 * connection is there, so a tap on the link asks again.
 */
internal fun linkFailedFeedback(
    result: LinkResult.Failed,
    place: FeedbackPlace,
): Feedback {
    val title = (fileFeedback(result.failure, place) ?: lostFeedback()).title
    return Feedback(FeedbackTone.Error, title, closable = true)
}

/** What hands [link] to the device, or null for a link that is not for it. */
internal fun linkIntent(link: DocLink): Intent? =
    when (link) {
        is DocLink.Web -> {
            Intent(Intent.ACTION_VIEW, link.address.toUri().normalizeScheme()).addCategory(Intent.CATEGORY_BROWSABLE)
        }

        is DocLink.App -> {
            val address = link.address.toUri().normalizeScheme()
            Intent(if (address.scheme == "tel") Intent.ACTION_DIAL else Intent.ACTION_SENDTO, address)
        }

        is DocLink.Place, is DocLink.Self, is DocLink.Other, is DocLink.Remote -> {
            null
        }
    }

/** Hands [link] to the device's browser or app; the document stays as it is. */
internal fun openOnDevice(
    context: Context,
    link: DocLink,
) {
    val intent = linkIntent(link) ?: return
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // The app went after the list opened; opening the list again shows its row disabled.
    }
}

/** Puts [text] on the clipboard; false when the device has none. */
internal fun copyText(
    context: Context,
    label: String,
    text: String,
): Boolean {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    return true
}
