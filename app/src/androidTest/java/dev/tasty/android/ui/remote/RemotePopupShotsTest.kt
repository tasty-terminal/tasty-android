package dev.tasty.android.ui.remote

import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.AppNet
import dev.tasty.android.MainActivity
import dev.tasty.android.R
import dev.tasty.android.core.SshConfigRead
import dev.tasty.android.net.PassphraseRequest
import dev.tasty.android.net.QuestionScreenTest
import dev.tasty.android.net.UserNameProposal
import dev.tasty.android.ui.theme.TastyTheme
import dev.tasty.android.workspace.WorkspaceScreen
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.HostKeyQuestionRecord
import uniffi.tasty_net.KeyboardInteractiveRecord
import uniffi.tasty_net.PromptLine
import java.io.File

/**
 * Draws each popup of the SSH questions, the key passphrase, the user name and the feedback frame
 * in the activity and saves a screenshot of it in the screenshot folder under the app's external
 * files ([SHOTS_DIR]), for the review of the drafts. Every value shown is made up here.
 */
@RunWith(AndroidJUnit4::class)
class RemotePopupShotsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val net = AppNet.of(context)
    private val dir = File(checkNotNull(context.getExternalFilesDir(null)), SHOTS_DIR)

    private fun shot(name: String) {
        instrumentation.waitForIdleSync()
        Thread.sleep(SETTLE_MS)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        dir.mkdirs()
        val file = File(dir, "api${Build.VERSION.SDK_INT}-$name.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        Log.i(TAG, "shot ${file.name} ${bitmap.width}x${bitmap.height}")
        assertTrue(file.length() > 0)
    }

    private fun question(
        name: String,
        ask: () -> Unit,
    ) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var host: SshQuestionHost? = null
            scenario.onActivity { host = it.questions }
            val asking = QuestionScreenTest.askUntilShown(net.prompts, checkNotNull(host), ask)
            try {
                checkNotNull(asking.shown)
                shot(name)
            } finally {
                asking.stop()
                net.prompts.withdraw()
                asking.join()
            }
        }
    }

    @Test
    fun questionPopups() {
        question("password") { net.prompts.password("me", "build.example.org") }
        question("passphrase") { net.prompts.passphrase("~/.ssh/id_ed25519") }
        question("keyboard-interactive") {
            net.prompts.keyboardInteractive(
                KeyboardInteractiveRecord(
                    "Two-step sign-in",
                    "Enter the code from your device.",
                    listOf(PromptLine("Verification code:", true), PromptLine("Password:", false)),
                ),
            )
        }
        question("host-key") {
            net.prompts.confirmHostKey(
                HostKeyQuestionRecord(
                    "build.example.org",
                    "ssh-ed25519",
                    "SHA256:3q2+7wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                ),
            )
        }
    }

    @Test
    fun keyPassphrasePopup() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val request = PassphraseRequest("deploy", net.connections)
            var host: KeyPassphraseHost? = null
            scenario.onActivity {
                host = it.passphrases
                it.passphrases.show(request)
            }
            shot("key-passphrase")
            checkNotNull(host).hide(request)
        }
    }

    private fun drawn(
        name: String,
        popup: @Composable () -> Unit,
    ) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                it.setContent {
                    // Where the activity puts its own popups.
                    TastyTheme(darkTheme = true) { WorkspaceScreen { popup() } }
                }
            }
            shot(name)
        }
    }

    @Test
    fun userNamePopups() {
        val config = SshConfigRead("Host box\n".toByteArray(), 1uL)
        drawn("user-name-offer") {
            UserNamePopup(UserNameProposal.Offer("box", "build.example.org", config), { _, _ -> }, {}, {})
        }
        drawn("user-name-edit-config") {
            UserNamePopup(
                UserNameProposal.EditConfig("build.example.org", UserNameProposal.Reason.OtherHost),
                { _, _ -> },
                {},
                {},
            )
        }
    }

    @Test
    fun feedbackPopups() {
        val samples =
            listOf(
                "feedback-sign-in" to Feedback(R.string.feedback_sign_in_title, R.string.feedback_auth_failed),
                "feedback-local-network" to
                    Feedback(
                        R.string.feedback_local_network_title,
                        R.string.feedback_local_network_denied,
                        actions = listOf(FeedbackAction.RequestPermission),
                    ),
                "feedback-remote-text" to
                    Feedback(
                        R.string.feedback_connection_title,
                        R.string.feedback_session_request_failed,
                        actions = listOf(FeedbackAction.TryAgain),
                        remoteText = "administratively prohibited: open failed",
                    ),
                "feedback-file" to
                    Feedback(R.string.feedback_files_title, R.string.feedback_file_not_found),
                "feedback-profile" to
                    Feedback(R.string.feedback_profile_title, R.string.feedback_profile_bad_file),
                "feedback-config" to
                    Feedback(
                        R.string.feedback_config_title,
                        R.string.feedback_user_required,
                        args = listOf("build.example.org"),
                        actions = listOf(FeedbackAction.EditConfig),
                    ),
            )
        for ((name, feedback) in samples) drawn(name) { FeedbackPopup(feedback, {}, {}) }
    }

    private companion object {
        const val TAG = "PopupShots"

        /** The screenshot folder under the app's external files. */
        const val SHOTS_DIR = "l2a-shots"
        const val SETTLE_MS = 700L
    }
}
