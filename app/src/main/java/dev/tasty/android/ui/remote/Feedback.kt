package dev.tasty.android.ui.remote

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.tasty.android.ui.PopupFrame
import dev.tasty.android.ui.parts.Band
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.RemoteText
import dev.tasty.android.ui.parts.RemoteTextFold
import dev.tasty.android.ui.parts.Replace
import io.github.tasty_terminal.tasty.R

/** What a piece of feedback offers next; the frame draws one button for each, with its words. */
enum class FeedbackAction(
    @param:StringRes val label: Int,
) {
    /** Open again. */
    TryAgain(R.string.btn_try_again),

    /** Open again a connection that closed. */
    Reconnect(R.string.btn_reconnect),

    /** Stop what runs. */
    Cancel(R.string.btn_cancel),

    /** Stop the connection in front of this one. */
    CancelOther(R.string.btn_cancel_other),

    /** Ask for the local network permission. */
    RequestPermission(R.string.btn_ask_permission),

    /** Open the app's system settings, where the permission is given. */
    OpenSettings(R.string.btn_open_settings),

    /** Set the host's shell. */
    SetShell(R.string.btn_set_shell),

    /** Open the app's SSH configuration to change it. */
    EditConfig(R.string.btn_edit_config),

    /** Go back to the Remote page. */
    GoToRemote(R.string.btn_go_remote),

    /** Read again what changed under the screen. */
    Reload(R.string.btn_reload),

    /** Take a key name out of the hosts that still name it. */
    RemoveFromHosts(R.string.key_remove_from_hosts),

    /** Run again the delete of a key that did not end. */
    FinishDelete(R.string.key_finish_delete),
}

/** Words of the app: a string resource and its arguments; an argument that is [Words] is read first. */
data class Words(
    @param:StringRes val id: Int,
    val args: List<Any> = emptyList(),
) {
    @Composable
    fun text(): String = stringResource(id, *args.map { if (it is Words) it.text() else it }.toTypedArray())
}

/** The words of [id] with [args]. */
fun words(
    @StringRes id: Int,
    vararg args: Any,
): Words = Words(id, args.toList())

/** Where a [FeedbackText] came from; its label says so, so it is never read as the app's own words. */
enum class TextSource(
    @param:StringRes val label: Int,
) {
    /** What the remote side sent. */
    Remote(R.string.text_from_remote),

    /** Lines read from the SSH configuration. */
    Config(R.string.text_from_config),

    /** The reason text that came with a failure. */
    Details(R.string.text_details),
}

/** Text others sent or wrote, shown as it came under its [source]'s label, and never logged. */
data class FeedbackText(
    val source: TextSource,
    val text: String,
) {
    // The text may hold anything the server or a file sent; it stays out of logs.
    override fun toString(): String = "FeedbackText($source)"
}

/**
 * What the feedback frame shows for one state or result: its [tone], a first line ([title]) that
 * names it, a second ([body]) when there is more to say, the text that came with it ([detail]),
 * the buttons ([actions], the main one first) and whether it is a past result the user may close
 * ([closable]). The screen picks the form: a [FeedbackBand] over its content, or a
 * [FeedbackReplace] in its place.
 *
 * The failure branch files (`ConnectionFeedback.kt`, `FileFailure.kt`, `ProfileFailure.kt`) make
 * these; the frame knows no failure type.
 */
data class Feedback(
    val tone: FeedbackTone,
    val title: Words? = null,
    val body: Words? = null,
    val detail: FeedbackText? = null,
    val actions: List<FeedbackAction> = emptyList(),
    val closable: Boolean = false,
)

/** An error with [title], the text that came with it and [actions]. */
fun failed(
    title: Words,
    body: Words? = null,
    detail: FeedbackText? = null,
    actions: List<FeedbackAction> = emptyList(),
): Feedback = Feedback(FeedbackTone.Error, title, body, detail, actions)

private fun feedbackText(
    source: TextSource,
    text: String?,
): FeedbackText? = text?.takeIf { it.isNotBlank() }?.let { FeedbackText(source, it) }

/** The reason text of a failure under Details, or null when it has none. */
fun details(text: String?): FeedbackText? = feedbackText(TextSource.Details, text)

/** What the remote sent, or null when it sent nothing. */
fun fromRemote(text: String?): FeedbackText? = feedbackText(TextSource.Remote, text)

/** Lines of the SSH configuration, or null when there are none. */
fun fromConfig(text: String?): FeedbackText? = feedbackText(TextSource.Config, text)

/**
 * A save that did not happen: "Not saved. Nothing changed." first, then the failure's own words
 * ([failure]'s title) and its text. A past result, so it closes.
 */
fun notSaved(failure: Feedback): Feedback =
    failure.copy(title = words(R.string.save_failed), body = failure.title, closable = true)

/**
 * The button a local network failure offers, read from the permission state when the failure is
 * shown: try again when the permission is there, ask for it when the system may still ask, and
 * the app's settings when it no longer asks.
 */
fun localNetworkAction(
    granted: Boolean,
    canAskAgain: Boolean,
): FeedbackAction =
    when {
        granted -> FeedbackAction.TryAgain
        canAskAgain -> FeedbackAction.RequestPermission
        else -> FeedbackAction.OpenSettings
    }

/** The text that came with a feedback, under its label; [rows] of it show while it is folded. */
@Composable
private fun DetailText(
    detail: FeedbackText,
    rows: Int = RemoteTextFold.ROWS,
) {
    RemoteText(stringResource(detail.source.label), detail.text, Modifier.fillMaxWidth(), fold = rows)
}

/**
 * [feedback] as a band over a screen's content. [onAction] gets a tapped button; [onClose], when
 * the feedback is [Feedback.closable], its close button. [enabled] says which buttons can be used
 * now, such as Reconnect while no network is there. [text], when given, is drawn under the words
 * in place of the feedback's detail. [rows] of the detail show while it is folded, and [busy] runs
 * a bar on the band's bottom edge.
 */
@Composable
fun FeedbackBand(
    feedback: Feedback,
    onAction: (FeedbackAction) -> Unit,
    modifier: Modifier = Modifier,
    onClose: (() -> Unit)? = null,
    enabled: (FeedbackAction) -> Boolean = { true },
    text: (@Composable () -> Unit)? = null,
    rows: Int = RemoteTextFold.ROWS,
    busy: Boolean = false,
) {
    val buttons: (@Composable FlowRowScope.() -> Unit)? =
        feedback.actions.takeIf { it.isNotEmpty() }?.let { actions ->
            {
                // The main one is first in the model and last in a band's row.
                for (action in actions.asReversed()) {
                    FrameButton(stringResource(action.label), { onAction(action) }, enabled = enabled(action))
                }
            }
        }
    Band(
        modifier = modifier,
        tone = feedback.tone,
        title = feedback.title?.text(),
        text = feedback.body?.text(),
        detail = text ?: feedback.detail?.let { { DetailText(it, rows) } },
        actions = buttons,
        onClose = onClose.takeIf { feedback.closable },
        busy = busy,
    )
}

/**
 * [feedback] in place of a screen's content, its buttons stacked full width, the main one first
 * and filled. A feedback with no title shows its body as the title.
 */
@Composable
fun FeedbackReplace(
    feedback: Feedback,
    onAction: (FeedbackAction) -> Unit,
    modifier: Modifier = Modifier,
    enabled: (FeedbackAction) -> Boolean = { true },
) {
    val title = feedback.title ?: feedback.body
    val buttons: (@Composable ColumnScope.() -> Unit)? =
        feedback.actions.takeIf { it.isNotEmpty() }?.let { actions ->
            {
                actions.forEachIndexed { index, action ->
                    FrameButton(
                        stringResource(action.label),
                        { onAction(action) },
                        primary = index == 0,
                        enabled = enabled(action),
                        block = true,
                    )
                }
            }
        }
    Replace(
        title = title?.text().orEmpty(),
        modifier = modifier,
        tone = feedback.tone,
        body = feedback.body.takeIf { feedback.title != null }?.text(),
        detail = feedback.detail?.let { { DetailText(it) } },
        actions = buttons,
    )
}

/**
 * The feedback popup: [feedback]'s words, the text that came with it, a close button and one
 * button for each action, the main one last. [onAction] gets the chosen action after the popup
 * closed.
 */
@Composable
fun FeedbackPopup(
    feedback: Feedback,
    onAction: (FeedbackAction) -> Unit,
    onDismiss: () -> Unit,
) {
    val title = feedback.title ?: feedback.body
    val body = feedback.body.takeIf { feedback.title != null }?.text()
    PopupFrame(title?.text().orEmpty(), onDismiss) { room ->
        PopupBody(room) {
            body?.let { BodyText(it) }
            feedback.detail?.let { DetailText(it) }
        }
        val close = stringResource(R.string.feedback_close) to onDismiss
        val actions =
            feedback.actions.asReversed().map { action ->
                stringResource(action.label) to {
                    onDismiss()
                    onAction(action)
                }
            }
        PopupActions(close, *actions.toTypedArray())
    }
}
