package dev.tasty.android.ui.remote

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.tasty.android.R
import dev.tasty.android.net.UserNameProposal
import dev.tasty.android.ui.InputPopup

/**
 * The popup for an open that ended with no user name ([UserNameProposal]). An offer asks for the
 * name in the input popup and hands it to [onUser], which writes it with
 * [UserNameProposal.Offer.write] and opens again; otherwise the feedback popup shows the host
 * and leads to the config editor ([onEditConfig]).
 */
@Composable
fun UserNamePopup(
    proposal: UserNameProposal,
    onUser: (UserNameProposal.Offer, String) -> Unit,
    onEditConfig: () -> Unit,
    onDismiss: () -> Unit,
) {
    when (proposal) {
        is UserNameProposal.Offer -> {
            InputPopup(
                title = stringResource(R.string.ssh_user_title, proposal.host),
                initial = "",
                placeholder = stringResource(R.string.ssh_user_hint),
                confirmLabel = stringResource(R.string.ssh_user_save),
                cancelLabel = stringResource(R.string.cancel),
                onConfirm = { onUser(proposal, it) },
                onDismiss = onDismiss,
            )
        }

        is UserNameProposal.EditConfig -> {
            FeedbackPopup(userNameFeedback(proposal), onAction = { onEditConfig() }, onDismiss = onDismiss)
        }
    }
}

/** The feedback of a user name the app does not offer to add. */
fun userNameFeedback(proposal: UserNameProposal.EditConfig): Feedback =
    Feedback(
        title = R.string.feedback_config_title,
        message = R.string.feedback_user_edit_config,
        args = listOf(proposal.host),
        actions = listOf(FeedbackAction.EditConfig),
    )
