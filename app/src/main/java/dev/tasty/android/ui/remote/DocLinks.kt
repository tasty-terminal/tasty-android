package dev.tasty.android.ui.remote

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import dev.tasty.android.remote.files.SftpPath
import dev.tasty.android.remote.files.SftpSessionState
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.files.Viewer
import dev.tasty.android.remote.files.ViewerDispatch
import dev.tasty.android.remote.files.sftpSessionState
import dev.tasty.android.remote.viewer.DocLink
import dev.tasty.android.ui.ListPopup
import dev.tasty.android.ui.PopupItem
import dev.tasty.android.ui.parts.Band
import dev.tasty.android.ui.parts.FeedbackTone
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

/** A tapped link whose list is open. The link stays out of logs, so this is no data class. */
class TappedLink(
    /** The link as the document gives it. */
    val text: String,
    val link: DocLink,
    /** The path on the remote, for a link that is one. */
    val path: String?,
    /** What a [DocLink.Remote] is; null for any other link. */
    val linked: LinkedPath? = null,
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

    /** Asking what the link [text] is failed; [failure] is null when the app had closed the session. */
    class Failed(
        val text: String,
        val failure: SftpFailure?,
    ) : LinkResult {
        /** Whether the document's connection is gone. */
        val lost: Boolean get() = failure == null || sftpSessionState(failure) == SftpSessionState.Lost
    }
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
 * The rows of [tapped] in order. [targets] are the ids of the document's elements, [connected]
 * whether its connection is there, and [handled] whether the device has an app for the address.
 */
fun linkChoices(
    tapped: TappedLink,
    targets: Collection<String>,
    connected: Boolean,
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
                listOf(go(link.name), LinkChoice(LinkRow.ShowInExplorer, connected))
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

/** The list a tapped link opens over the document; its title is the link as the document gives it. */
@Composable
fun LinkList(
    tapped: TappedLink,
    choices: List<LinkChoice>,
    onChoose: (LinkRow) -> Unit,
    onDismiss: () -> Unit,
) {
    val items =
        choices.map { choice ->
            PopupItem.Action(stringResource(choice.row.label), choice.enabled) { onChoose(choice.row) }
        }
    ListPopup(tapped.text, items, onDismiss)
}

/** [LinkList] with the rows the device and the document allow now. */
@Composable
fun LinkListOf(
    tapped: TappedLink,
    targets: Collection<String>,
    connected: Boolean,
    onChoose: (LinkRow) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val handled = remember(tapped) { linkIntent(tapped.link)?.resolveActivity(context.packageManager) != null }
    LinkList(tapped, linkChoices(tapped, targets, connected, handled), onChoose, onDismiss)
}

/** The band of [result] over the document. */
@Composable
fun LinkResultBand(
    result: LinkResult,
    place: FeedbackPlace,
    onAction: (FeedbackAction) -> Unit,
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
            FeedbackBand(explorerBandFeedback(band, place), onAction, onClose = onClose)
        }

        is LinkResult.Failed -> {
            FeedbackBand(
                linkFailedFeedback(result, place),
                onAction,
                onClose = onClose,
                text = {
                    Text(result.text, style = lineStyle(T.fontSizeBody, T.textSecondary, family = T.fontMono))
                },
            )
        }
    }
}

/**
 * The words of a link that could not be followed: the failure's title. The document stays, so the
 * only button is Reconnect, when its connection is gone: it receives the document again.
 */
internal fun linkFailedFeedback(
    result: LinkResult.Failed,
    place: FeedbackPlace,
): Feedback {
    val words = result.failure?.let { fileFeedback(it, place) } ?: lostFeedback()
    val actions = if (result.lost) listOf(FeedbackAction.Reconnect) else emptyList()
    return failed(words.title ?: words(R.string.file_lost), actions = actions).copy(closable = true)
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
