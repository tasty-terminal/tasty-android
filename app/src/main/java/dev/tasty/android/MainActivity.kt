package dev.tasty.android

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import dev.tasty.android.net.AndroidLocalNetworkPermission
import dev.tasty.android.net.LocalNetworkRequester
import dev.tasty.android.settings.LanguageSetting
import dev.tasty.android.ui.remote.KeyPassphraseHost
import dev.tasty.android.ui.remote.KeyPassphrasePopup
import dev.tasty.android.ui.remote.LocalNetworkAsk
import dev.tasty.android.ui.remote.SshQuestionHost
import dev.tasty.android.ui.remote.SshQuestionPopup
import dev.tasty.android.ui.theme.TastyTheme
import dev.tasty.android.workspace.WorkspaceScreen

/**
 * The one activity. While it is started it is the screen of the SSH questions, of the passphrases
 * of app keys and of the local network permission request: it attaches them in [onStart] and
 * detaches them in [onStop], so a question or a request never waits on a screen the user cannot
 * see.
 *
 * The permission request carries the gate's generation. The generation of the request on screen is
 * kept across a recreation of the activity (`savedInstanceState`), and the system hands the
 * result to the new activity's launcher, which gives it back with that generation; the gate ends
 * only the waits of that generation, and a late one only updates the permission state.
 */
class MainActivity : ComponentActivity() {
    /** The question screen; tests read it. */
    internal val questions = SshQuestionHost()

    /** The passphrase screen; tests read it. */
    internal val passphrases = KeyPassphraseHost()

    // The generation of the request on screen, or NO_REQUEST.
    private var requested = NO_REQUEST

    private val permission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val generation = requested
            requested = NO_REQUEST
            if (generation != NO_REQUEST) AppNet.of(this).gate.onRequestResult(generation, granted)
        }

    private val requester =
        LocalNetworkRequester { generation ->
            requested = generation
            LocalNetworkAsk.markAsked(this)
            permission.launch(AndroidLocalNetworkPermission.NAME)
        }

    /**
     * The local network buttons of the failure screens. A request from them carries no
     * generation; while the gate's request is on screen it starts none.
     */
    val localNetwork by lazy {
        LocalNetworkAsk(this, AndroidLocalNetworkPermission(this)) {
            if (requested == NO_REQUEST) permission.launch(AndroidLocalNetworkPermission.NAME)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        // From Android 13 on the system applies the app language; a choice kept from an older
        // Android moves there once. Before that the app puts its own choice over the device's.
        LanguageSetting.moveToSystemOnce(newBase)
        super.attachBaseContext(LanguageSetting.localized(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requested = savedInstanceState?.getLong(REQUESTED, NO_REQUEST) ?: NO_REQUEST
        // The app is always dark, so the system bars draw light icons whatever the system theme.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setContent {
            TastyTheme(darkTheme = true) {
                // Inside the workspace's own area, so the popups end above the keyboard.
                WorkspaceScreen {
                    SshQuestionPopup(questions)
                    KeyPassphrasePopup(passphrases)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val net = AppNet.of(this)
        // The app signals start with the process; when that failed, each start tries again.
        net.hub.restart()
        net.gate.attach(requester)
        net.prompts.attach(questions)
        net.connections.passphraseScreen = passphrases
    }

    override fun onStop() {
        val net = AppNet.of(this)
        net.gate.detach(requester)
        net.prompts.detach(questions)
        if (net.connections.passphraseScreen === passphrases) net.connections.passphraseScreen = null
        // A passphrase asked on this screen gets none: the open does not wait on a screen that left.
        passphrases.request.value?.dismiss()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(REQUESTED, requested)
    }

    private companion object {
        const val REQUESTED = "dev.tasty.android.localNetworkRequest"
        const val NO_REQUEST = -1L
    }
}
