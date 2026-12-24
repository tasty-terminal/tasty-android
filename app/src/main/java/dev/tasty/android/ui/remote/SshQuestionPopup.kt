package dev.tasty.android.ui.remote

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import dev.tasty.android.net.SshQuestion
import dev.tasty.android.net.SshQuestionHandle
import dev.tasty.android.net.SshQuestionScreen
import dev.tasty.android.ui.FieldPopup
import dev.tasty.android.ui.FieldRun
import dev.tasty.android.ui.PopupAction
import dev.tasty.android.ui.PopupButtons
import dev.tasty.android.ui.PopupField
import dev.tasty.android.ui.PopupFrame
import dev.tasty.android.ui.fieldOf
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
            RoundPopup(question, handle::answer, handle::dismiss)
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
    val run = remember { FieldRun() }
    FieldPopup(title, twoActions(onDismiss, confirmLabel, confirm), onDismiss, run = run) {
        lines.forEachIndexed { index, line -> run.Words(line, index) }
        Box(Modifier.fieldOf(run, 0)) {
            PopupField(
                values[0],
                "",
                focus,
                onChange = {
                    if (it.text != values[0].text) run.typed()
                    values[0] = it
                },
                onDone = confirm,
                visualTransformation = PasswordVisualTransformation(),
                keyboardType = KeyboardType.Password,
            )
        }
    }
}

/** The prompts of a sign-in round, each over a field. [onAnswer] gets what was typed, as in [SecretPopup]. */
@Composable
internal fun RoundPopup(
    round: SshQuestion.KeyboardInteractive,
    onAnswer: (List<CharArray>) -> Unit,
    onDismiss: () -> Unit,
) {
    val values = remember { mutableStateListOf(*Array(round.prompts.size) { TextFieldValue("") }) }
    val focus = remember { List(round.prompts.size) { FocusRequester() } }
    LaunchedEffect(Unit) { focus.firstOrNull()?.requestFocus() }
    val confirm = {
        val typed = values.map { it.text.toCharArray() }
        for (i in values.indices) values[i] = TextFieldValue("")
        onAnswer(typed)
    }
    val run = remember { FieldRun() }
    FieldPopup(
        stringResource(R.string.ssh_round_title),
        twoActions(onDismiss, stringResource(R.string.ssh_send), confirm),
        onDismiss,
        run = run,
    ) {
        if (round.name.isNotBlank() || round.instructions.isNotBlank()) {
            run.Caption(stringResource(R.string.ssh_server_says), SAYS)
            if (round.name.isNotBlank()) run.Words(round.name, NAME)
            if (round.instructions.isNotBlank()) run.Words(round.instructions, INSTRUCTIONS)
        }
        round.prompts.forEachIndexed { index, prompt ->
            run.Caption(stringResource(R.string.ssh_server_asks), PROMPTS + index * 2)
            run.Words(prompt.text, PROMPTS + index * 2 + 1)
            val last = index == round.prompts.lastIndex
            Box(Modifier.fieldOf(run, index)) {
                PopupField(
                    values[index],
                    "",
                    focus[index],
                    onChange = {
                        if (it.text != values[index].text) run.typed()
                        values[index] = it
                    },
                    onDone = confirm,
                    visualTransformation =
                        if (prompt.echo) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardType = if (prompt.echo) KeyboardType.Text else KeyboardType.Password,
                    imeAction = if (last) ImeAction.Done else ImeAction.Next,
                )
            }
        }
    }
}

/** Where the texts of a round stand in its popup; two for each prompt come after [PROMPTS]. */
private const val SAYS = 0
private const val NAME = 1
private const val INSTRUCTIONS = 2
private const val PROMPTS = 3

@Composable
private fun FieldRun.Caption(
    text: String,
    index: Int,
) = Words(text, index, T.textMuted, T.fontSizeCaption)

@Composable
private fun twoActions(
    onCancel: () -> Unit,
    label: String,
    onConfirm: () -> Unit,
) = listOf(
    PopupAction(stringResource(R.string.cancel), primary = false, onClick = onCancel),
    PopupAction(label, primary = true, onClick = onConfirm),
)

@Composable
private fun HostKeyPopup(
    key: SshQuestion.HostKey,
    handle: SshQuestionHandle,
) {
    PopupFrame(stringResource(R.string.ssh_host_key_title), handle::dismiss) {
        PopupBody {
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

/** The body of a popup. It scrolls in what the title and the buttons, however tall, leave of the height. */
@Composable
internal fun ColumnScope.PopupBody(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .weight(1f, fill = false)
            .verticalScroll(rememberScrollState())
            .padding(start = T.androidPopupPaddingX, end = T.androidPopupPaddingX, top = T.androidPopupPaddingX),
        verticalArrangement = Arrangement.spacedBy(T.spaceSm),
    ) {
        content()
    }
}

/** The buttons of a popup: the last action is the primary one. */
@Composable
internal fun PopupActions(vararg actions: Pair<String, () -> Unit>) {
    PopupButtons(
        actions.mapIndexed { index, (label, onClick) ->
            PopupAction(label, primary = index == actions.lastIndex, onClick = onClick)
        },
    )
}

@Composable
internal fun BodyText(text: String) {
    Text(text, color = T.textPrimary, fontSize = T.androidPopupFontSize)
}

@Composable
internal fun CaptionText(text: String) {
    Text(text, color = T.textMuted, fontSize = T.fontSizeCaption)
}
