package dev.tasty.android.ui.remote

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.res.stringResource
import dev.tasty.android.net.PassphraseRequest
import dev.tasty.android.net.PassphraseScreen
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The screen that asks for the passphrase of a locked key in the app's key store; the activity
 * attaches it to [dev.tasty.android.net.PassphraseRelay]. [show] and [hide] only set [request],
 * which the UI collects, so they return at once on any thread.
 */
class KeyPassphraseHost : PassphraseScreen {
    private val current = MutableStateFlow<PassphraseRequest?>(null)

    /** The request to show, or null. */
    val request: StateFlow<PassphraseRequest?> = current.asStateFlow()

    override fun show(request: PassphraseRequest) {
        current.value = request
    }

    override fun hide(request: PassphraseRequest) {
        current.compareAndSet(request, null)
    }
}

/**
 * The popup for the passphrase of the app key [KeyPassphraseHost] holds, if any. Closing it gives
 * no passphrase, and the key is not opened. A wrong passphrase ends that open; the next open asks
 * again. The typed text is held as [SshQuestionPopup] holds it.
 */
@Composable
fun KeyPassphrasePopup(host: KeyPassphraseHost) {
    val request by host.request.collectAsState()
    val shown = request ?: return
    key(shown) {
        SecretPopup(
            title = stringResource(R.string.ssh_key_passphrase_title),
            lines = listOf(stringResource(R.string.ssh_key_passphrase_of, shown.keyName)),
            confirmLabel = stringResource(R.string.ssh_unlock),
            onAnswer = { shown.answer(it) },
            onDismiss = shown::dismiss,
        )
    }
}
