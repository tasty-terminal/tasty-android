package dev.tasty.android.ui.remote

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import dev.tasty.android.net.SshQuestion
import dev.tasty.android.net.SshQuestionHandle
import dev.tasty.android.net.SshQuestionScreen
import dev.tasty.android.ui.PopupButton
import dev.tasty.android.ui.PopupField
import dev.tasty.android.ui.PopupFrame
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import dev.tasty.android.ui.TastyTokens as T

/**
 * The screen the question broker shows SSH questions on ([dev.tasty.android.net.SshPromptBroker]).
 * [show] and [hide] only set [question], which the UI collects, so they return at once on the
 * broker's screen thread. The activity attaches it while it is started.
 */
class SshQuestionHost : SshQuestionScreen {
    private val current = MutableStateFlow<SshQuestionHandle?>(null)

    /** The question to show, or null. */
    val question: StateFlow<SshQuestionHandle?> = current.asStateFlow()

    override fun show(question: SshQuestionHandle) {
        current.value = question
    }

    override fun hide(question: SshQuestionHandle) {
        current.compareAndSet(question, null)
    }
}

/**
 * The popup of the SSH question [host] holds, if any: a password, a key file passphrase, a
 * keyboard-interactive round or a new host key. It shows only what the question gave, with the
 * server's own words marked as such. It closes itself once the question ended
 * ([SshQuestionHandle.closed]), also when the hide comes late.
 *
 * The typed text lives in the fields' state as Kotlin strings, which cannot be wiped; the char
 * arrays handed to the broker are cleared by it, and the fields are emptied once answered. The
 * text input service and the keyboard may keep copies of their own that the app cannot reach.
 */
@Composable
fun SshQuestionPopup(host: SshQuestionHost) {
    val handle by host.question.collectAsState()
    val shown = handle ?: return
    key(shown) {
        val closed by shown.closed.collectAsState()
        if (!closed) QuestionPopup(shown)
    }
}

@Composable
private fun QuestionPopup(handle: SshQuestionHandle) {
    when (val question = handle.question) {
        is SshQuestion.Password -> {
            SecretPopup(
                title = stringResource(R.string.ssh_password_title),
                lines = listOf(stringResource(R.string.ssh_password_for, question.user, question.host)),
                confirmLabel = stringResource(R.string.ssh_sign_in),
                onAnswer = { handle.answer(it) },
                onDismiss = handle::dismiss,
            )
        }

        is SshQuestion.Passphrase -> {
            SecretPopup(
                title = stringResource(R.string.ssh_passphrase_title),
                lines = listOf(stringResource(R.string.ssh_passphrase_of_file, question.keyFile)),
                confirmLabel = stringResource(R.string.ssh_unlock),
                onAnswer = { handle.answer(it) },
                onDismiss = handle::dismiss,
            )
        }

        is SshQuestion.KeyboardInteractive -> {
            RoundPopup(question, handle)
        }

        is SshQuestion.HostKey -> {
            HostKeyPopup(question, handle)
        }
    }
}

/**
 * A popup with lines of text and one hidden field, for a password or a passphrase. [onAnswer]
 * gets the typed characters in a new array, which its receiver clears.
 */
@Composable
internal fun SecretPopup(
    title: String,
    lines: List<String>,
    confirmLabel: String,
    onAnswer: (CharArray) -> Unit,
    onDismiss: () -> Unit,
) {
    val values = remember { mutableStateListOf(TextFieldValue("")) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val confirm = {
        val typed = values[0].text.toCharArray()
        values[0] = TextFieldValue("")
        onAnswer(typed)
    }
    PopupFrame(title, onDismiss) { room ->
        PopupBody(room) {
            for (line in lines) BodyText(line)
            PopupField(
                values[0],
                "",
                focus,
                onChange = { values[0] = it },
                onDone = confirm,
                visualTransformation = PasswordVisualTransformation(),
                keyboardType = KeyboardType.Password,
            )
        }
        PopupActions(
            stringResource(R.string.cancel) to onDismiss,
            confirmLabel to confirm,
        )
    }
}

@Composable
private fun RoundPopup(
    round: SshQuestion.KeyboardInteractive,
    handle: SshQuestionHandle,
) {
    val values = remember { mutableStateListOf(*Array(round.prompts.size) { TextFieldValue("") }) }
    val focus = remember { List(round.prompts.size) { FocusRequester() } }
    LaunchedEffect(Unit) { focus.firstOrNull()?.requestFocus() }
    val confirm = {
        val typed = values.map { it.text.toCharArray() }
        for (i in values.indices) values[i] = TextFieldValue("")
        handle.answer(typed)
    }
    PopupFrame(stringResource(R.string.ssh_round_title), handle::dismiss) { room ->
        PopupBody(room) {
            if (round.name.isNotBlank() || round.instructions.isNotBlank()) {
                CaptionText(stringResource(R.string.ssh_server_says))
                if (round.name.isNotBlank()) BodyText(round.name)
                if (round.instructions.isNotBlank()) BodyText(round.instructions)
            }
            round.prompts.forEachIndexed { index, prompt ->
                CaptionText(stringResource(R.string.ssh_server_asks))
                BodyText(prompt.text)
                val last = index == round.prompts.lastIndex
                PopupField(
                    values[index],
                    "",
                    focus[index],
                    onChange = { values[index] = it },
                    onDone = confirm,
                    visualTransformation =
                        if (prompt.echo) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardType = if (prompt.echo) KeyboardType.Text else KeyboardType.Password,
                    imeAction = if (last) ImeAction.Done else ImeAction.Next,
                )
            }
        }
        PopupActions(
            stringResource(R.string.cancel) to handle::dismiss,
            stringResource(R.string.ssh_send) to confirm,
        )
    }
}

@Composable
private fun HostKeyPopup(
    key: SshQuestion.HostKey,
    handle: SshQuestionHandle,
) {
    PopupFrame(stringResource(R.string.ssh_host_key_title), handle::dismiss) { room ->
        PopupBody(room) {
            BodyText(stringResource(R.string.ssh_host_key_unknown, key.host))
            CaptionText(stringResource(R.string.ssh_host_key_type))
            BodyText(key.keyType)
            CaptionText(stringResource(R.string.ssh_host_key_fingerprint))
            BodyText(key.fingerprint)
            BodyText(stringResource(R.string.ssh_host_key_check))
        }
        PopupActions(
            stringResource(R.string.ssh_host_key_reject) to { handle.confirm(false) },
            stringResource(R.string.ssh_host_key_trust) to { handle.confirm(true) },
        )
    }
}

/** The scrolling body of a popup, leaving [room] for the title and the action row. */
@Composable
internal fun PopupBody(
    room: Dp,
    content: @Composable () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(max = room - T.androidPopupTitleHeight - T.androidPopupRowHeight - T.androidPopupPaddingX * 2)
            .verticalScroll(rememberScrollState())
            .padding(start = T.androidPopupPaddingX, end = T.androidPopupPaddingX, top = T.androidPopupPaddingX),
        verticalArrangement = Arrangement.spacedBy(T.spaceSm),
    ) {
        content()
    }
}

/** The action row: the last action is the primary one. */
@Composable
internal fun PopupActions(vararg actions: Pair<String, () -> Unit>) {
    Row(
        Modifier.fillMaxWidth().padding(T.androidPopupPaddingX),
        horizontalArrangement = Arrangement.spacedBy(T.spaceSm, Alignment.End),
    ) {
        actions.forEachIndexed { index, (label, onClick) ->
            PopupButton(label, primary = index == actions.lastIndex, enabled = true, onClick = onClick)
        }
    }
}

@Composable
internal fun BodyText(text: String) {
    Text(text, color = T.textPrimary, fontSize = T.androidPopupFontSize)
}

@Composable
internal fun CaptionText(text: String) {
    Text(text, color = T.textMuted, fontSize = T.fontSizeCaption)
}
