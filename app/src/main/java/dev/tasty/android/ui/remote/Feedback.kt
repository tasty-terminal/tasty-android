package dev.tasty.android.ui.remote

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.tasty.android.R
import dev.tasty.android.ui.PopupFrame

/** What a failure screen offers next; the shared frame draws one button for each. */
enum class FeedbackAction {
    /** Open again. */
    TryAgain,

    /** Ask for the local network permission. */
    RequestPermission,

    /** Open the app's system settings, where the permission is given. */
    OpenSettings,

    /** Open the app's SSH configuration to change it. */
    EditConfig,
}

/**
 * What the shared feedback frame shows for one failure: the words ([title], [message] with
 * [args]), the buttons, and text the remote side or the configuration sent ([remoteText]), shown
 * as such and never logged. The failure branch files (`ConnectionFeedback.kt`, `FileFailure.kt`,
 * `ProfileFailure.kt`) make these; the frame knows no failure type.
 */
data class Feedback(
    @param:StringRes val title: Int,
    @param:StringRes val message: Int,
    val args: List<String> = emptyList(),
    val actions: List<FeedbackAction> = emptyList(),
    val remoteText: String? = null,
) {
    // The remote text may hold anything the server sent; it stays out of logs.
    override fun toString(): String = "Feedback(actions=$actions, remoteText=${remoteText != null})"
}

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

/**
 * The shared feedback popup: [feedback]'s words, the remote text under its own heading, a close
 * button and one button for each action, the last one primary. [onAction] gets the chosen action
 * after the popup closed.
 */
@Composable
fun FeedbackPopup(
    feedback: Feedback,
    onAction: (FeedbackAction) -> Unit,
    onDismiss: () -> Unit,
) {
    val message = stringResource(feedback.message, *feedback.args.toTypedArray())
    PopupFrame(stringResource(feedback.title), onDismiss) { room ->
        PopupBody(room) {
            BodyText(message)
            feedback.remoteText?.takeIf { it.isNotBlank() }?.let { text ->
                CaptionText(stringResource(R.string.feedback_remote_text))
                BodyText(text)
            }
        }
        val close = stringResource(R.string.feedback_close) to onDismiss
        val actions =
            feedback.actions.map { action ->
                stringResource(actionLabel(action)) to {
                    onDismiss()
                    onAction(action)
                }
            }
        PopupActions(close, *actions.toTypedArray())
    }
}

@StringRes
private fun actionLabel(action: FeedbackAction): Int =
    when (action) {
        FeedbackAction.TryAgain -> R.string.feedback_try_again
        FeedbackAction.RequestPermission -> R.string.feedback_request_permission
        FeedbackAction.OpenSettings -> R.string.feedback_open_settings
        FeedbackAction.EditConfig -> R.string.feedback_edit_config
    }
