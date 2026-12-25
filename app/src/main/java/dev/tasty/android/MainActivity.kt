package dev.tasty.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.tasty.android.net.AndroidLocalNetworkPermission
import dev.tasty.android.net.LocalNetworkRequester
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.LanguageSetting
import dev.tasty.android.settings.transfer.SettingsTransfer
import dev.tasty.android.ui.LocalBesideAnotherApp
import dev.tasty.android.ui.remote.KeyPassphraseHost
import dev.tasty.android.ui.remote.KeyPassphrasePopup
import dev.tasty.android.ui.remote.LocalNetworkAsk
import dev.tasty.android.ui.remote.SshQuestionHost
import dev.tasty.android.ui.remote.SshQuestionPopup
import dev.tasty.android.ui.theme.TastyTheme
import dev.tasty.android.workspace.AppKeys
import dev.tasty.android.workspace.LocalAppKeys
import dev.tasty.android.workspace.WorkspaceScreen
import kotlinx.coroutines.launch

/**
 * The one activity. While it is started it is the screen of the SSH questions, of the passphrases
 * of app keys and of the local network permission request: it attaches them in [onStart] and
 * detaches them in [onStop], so a question or a request never waits on a screen the user cannot
 * see. An activity that stops to be made again at once (it turned, or took another language) hands
 * them on to the next one instead, which shows them again; their time goes on counting.
 *
 * The permission request carries the gate's generation. The generation of the request on screen is
 * kept across a recreation of the activity (`savedInstanceState`), and the system hands the
 * result to the new activity's launcher, which gives it back with that generation; the gate ends
 * only the waits of that generation, and a late one only updates the permission state. A request
 * that comes while the system window is on screen opens no other window: it waits for that one,
 * and gets the permission state the window leaves, not the window's answer.
 */
class MainActivity : ComponentActivity() {
    /** The question screen; tests read it. */
    internal val questions = SshQuestionHost()

    /** The passphrase screen; tests read it. */
    internal val passphrases = KeyPassphraseHost()

    /** Where keys go before the views: recordings and the app's own keys. */
    internal val appKeys = AppKeys()

    // The generation of the request on screen, WITHOUT_GENERATION for one of the buttons, or NO_REQUEST.
    private var requested = NO_REQUEST

    // The generation of a request that came while the window was on screen, or NO_REQUEST.
    private var waiting = NO_REQUEST

    private val permission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val generation = requested
            val later = waiting
            requested = NO_REQUEST
            waiting = NO_REQUEST
            val gate = AppNet.of(this).gate
            if (generation != NO_REQUEST && generation != WITHOUT_GENERATION) gate.onRequestResult(generation, granted)
            if (later != NO_REQUEST) gate.onRequestResult(later, AndroidLocalNetworkPermission(this).granted())
        }

    private val requester =
        LocalNetworkRequester { generation ->
            if (requested != NO_REQUEST) {
                // The window is on screen: the request waits for it.
                waiting = generation
                return@LocalNetworkRequester
            }
            requested = generation
            LocalNetworkAsk.markAsked(this)
            permission.launch(AndroidLocalNetworkPermission.NAME)
        }

    /**
     * The local network buttons of the failure screens. A request from them carries no
     * generation; while a window is on screen it starts none, and a gate request that comes while
     * its window is on screen waits for it as for the gate's own.
     */
    val localNetwork by lazy {
        LocalNetworkAsk(this, AndroidLocalNetworkPermission(this)) {
            if (requested == NO_REQUEST) {
                requested = WITHOUT_GENERATION
                permission.launch(AndroidLocalNetworkPermission.NAME)
            }
        }
    }

    // How often the app had taken another language by itself when this activity read its own.
    private var remakes = 0

    // Whether the input goes to this activity when it is resumed, and not to one beside it.
    private var topResumed = false
    private var besideAnotherApp by mutableStateOf(false)

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        topResumed = isTopResumedActivity
        lookBeside()
    }

    override fun onResume() {
        super.onResume()
        lookBeside()
    }

    override fun onMultiWindowModeChanged(
        isInMultiWindowMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        lookBeside()
    }

    private fun lookBeside() {
        besideAnotherApp = isInMultiWindowMode && !topResumed
    }

    override fun attachBaseContext(newBase: Context) {
        remakes = SettingsTransfer.of(newBase).remakes.value
        // From Android 13 on the system applies the app language; a choice kept from an older
        // Android moves there once. Before that the app puts its own choice over the device's.
        LanguageSetting.moveToSystemOnce(newBase)
        super.attachBaseContext(LanguageSetting.localized(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requested = savedInstanceState?.getLong(REQUESTED, NO_REQUEST) ?: NO_REQUEST
        waiting = savedInstanceState?.getLong(WAITING, NO_REQUEST) ?: NO_REQUEST
        // Bars put away at a size without an answer are of the window that was there then.
        if (savedInstanceState == null) AppSettings.of(this).updateLayouts { it.copy(passing = null) }
        // The app is always dark, so the system bars draw light icons whatever the system theme.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        // An import can end when no page of it is open, so the activity itself takes its language.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SettingsTransfer.of(this@MainActivity).remakes.collect { if (it != remakes) recreate() }
            }
        }
        setContent {
            TastyTheme(darkTheme = true) {
                CompositionLocalProvider(
                    LocalAppKeys provides appKeys,
                    LocalBesideAnotherApp provides besideAnotherApp,
                ) {
                    // Inside the workspace's own area, so the popups end above the keyboard.
                    val question by questions.question.collectAsStateWithLifecycle()
                    val passphrase by passphrases.request.collectAsStateWithLifecycle()
                    WorkspaceScreen(overlayOpen = question != null || passphrase != null) {
                        SshQuestionPopup(questions)
                        KeyPassphrasePopup(passphrases)
                    }
                }
            }
        }
    }

    // Lint takes the override of this public Activity method for a call into androidx's own
    // ComponentActivity, which it restricts.
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        appKeys.dispatch(event, AppSettings.of(this).keys.value) || super.dispatchKeyEvent(event)

    override fun onStart() {
        super.onStart()
        val net = AppNet.of(this)
        // The app signals start with the process; when that failed, each start tries again.
        net.hub.restart()
        net.gate.attach(requester)
        net.prompts.attach(questions)
        net.passphrases.attach(passphrases)
    }

    override fun onStop() {
        val net = AppNet.of(this)
        if (isChangingConfigurations) {
            net.gate.handOver(requester)
            net.prompts.handOver(questions)
            net.passphrases.handOver(passphrases)
        } else {
            // What was asked on this screen gets no answer: nothing waits on a screen that left.
            net.gate.detach(requester)
            net.prompts.detach(questions)
            net.passphrases.detach(passphrases)
        }
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(REQUESTED, requested)
        outState.putLong(WAITING, waiting)
    }

    private companion object {
        const val REQUESTED = "dev.tasty.android.localNetworkRequest"
        const val WAITING = "dev.tasty.android.localNetworkWaiting"
        const val NO_REQUEST = -1L
        const val WITHOUT_GENERATION = -2L
    }
}
