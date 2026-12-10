package dev.tasty.android.ui.remote

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.AppNet
import dev.tasty.android.core.SshHostBlock
import dev.tasty.android.net.SshKeyFixtures
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.LanguageDevice
import dev.tasty.android.ui.ScreenShots.shot
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Screenshots of the SSH config, Add host, Keys and settings check pages in each language of the
 * app ([ScreenShots][dev.tasty.android.ui.ScreenShots]), for the review against the design, and a
 * key row with the font made larger. The hosts point at a closed port of the device itself; what
 * the test adds to the app's files is taken out again.
 */
@RunWith(AndroidJUnit4::class)
class RemoteConfigShotsTest {
    @get:Rule
    val rule = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val net = AppNet.of(context)
    private var config: ByteArray? = null
    private var fontScale: String? = null

    @After
    fun putBack() {
        fontScale?.let { shell("settings put system font_scale $it") }
        clear()
        config?.let(net.sshFolder::writeConfig)
        LanguageDevice.reset()
    }

    private fun shell(command: String): String {
        val out = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(out).use { String(it.readBytes()).trim() }
    }

    /** Takes the test's hosts and keys out of the app's files. */
    private fun clear() {
        for (profile in net.profiles.list().filter { it.alias.startsWith(PREFIX) }) {
            net.connections.removeProfile(net.profiles, profile.id)
        }
        for (key in net.keys.names().filter { it.startsWith(PREFIX) }) {
            net.connections.deleteKey(net.profiles, net.keys, key)
        }
    }

    /** A config with seven Host blocks, a key used by all of their hosts and a key no host uses. */
    private fun addHosts() {
        net.sshFolder.prepare()
        val text = net.sshFolder.readConfig().text
        if (config == null) config = text
        net.sshFolder.writeConfig(ByteArray(0))
        net.keys.importKey(USED_KEY, SshKeyFixtures.OPENSSH_PLAIN.toByteArray())
        net.keys.importKey(SPARE_KEY, SshKeyFixtures.PEM_EC.toByteArray())
        for (alias in HOSTS) {
            net.sshFolder.addHost(net.sshFolder.readConfig().text, SshHostBlock(alias, "127.0.0.1", "dev", 9u))
            net.profiles.add(alias, listOf(USED_KEY))
        }
    }

    private fun text(id: Int): String = LanguageDevice.activity().getString(id)

    private fun text(
        id: Int,
        vararg args: Any,
    ): String = LanguageDevice.activity().getString(id, *args)

    private fun waitForText(label: String) {
        rule.waitUntil(WAIT_MS) { rule.onAllNodesWithText(label, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun openRemote() {
        val menu = text(R.string.menu_open)
        val button =
            SemanticsMatcher("click label $menu") { it.config.getOrNull(SemanticsActions.OnClick)?.label == menu }
        repeat(MENU_TRIES) { attempt ->
            if (attempt > 0) LanguageDevice.settle()
            rule.waitForIdle()
            rule.onNode(button).performClick()
            val shown =
                runCatching {
                    rule.waitUntil(WAIT_MS / MENU_TRIES) {
                        rule.onAllNodesWithText(text(R.string.menu_remote)).fetchSemanticsNodes().isNotEmpty()
                    }
                }
            if (shown.isSuccess) {
                rule.onNodeWithText(text(R.string.menu_remote)).performClick()
                waitForText(text(R.string.remote_title))
                rule.waitForIdle()
                return
            }
        }
        error("the Tasty menu did not open")
    }

    private fun more() = rule.onNodeWithContentDescription(text(R.string.page_more)).performClick()

    private fun back() = rule.onNodeWithContentDescription(text(R.string.page_back)).performClick()

    private fun field(index: Int) = rule.onAllNodes(hasSetTextAction())[index]

    private fun keyboardShown(): Boolean {
        var shown = false
        instrumentation.runOnMainSync {
            val view = LanguageDevice.activity().window.decorView
            shown = ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        return shown
    }

    private fun configScenes(name: (String) -> Unit) {
        more()
        waitForText(text(R.string.remote_keys))
        name("remote-more")
        rule.onNodeWithText(text(R.string.remote_edit_config)).performClick()
        waitForText("Host ${HOSTS.first()}")
        name("config")
        field(0).performTextInput("Host $PREFIX-new\n    HostName new.example\n")
        back()
        waitForText(text(R.string.discard_title))
        name("config-discard")
        rule.onNodeWithText(text(R.string.discard_keep)).performClick()
        rule.onNodeWithContentDescription(text(R.string.config_save)).performClick()
        waitForText(text(R.string.config_hosts_heading))
        rule.onNodeWithText("$PREFIX-new").performClick()
        name("config-blocks")
        back()
        waitForText(text(R.string.remote_title))
    }

    private fun addScenes(name: (String) -> Unit) {
        rule.onNodeWithContentDescription(text(R.string.remote_add_host)).performClick()
        waitForText(text(R.string.add_title))
        name("add")
        field(0).performTextInput("#$PREFIX")
        field(1).performTextInput("127.0.0.1")
        field(3).performTextInput("70000")
        // A field's refusal is read as its error, not as a text of its own.
        val refused = SemanticsMatcher.expectValue(SemanticsProperties.Error, text(R.string.add_alias_hash))
        rule.waitUntil(WAIT_MS) { rule.onAllNodes(refused).fetchSemanticsNodes().isNotEmpty() }
        name("add-refused")
        // With the keyboard open, the field with focus and its reason stay above it.
        field(3).performClick()
        val keyboard = runCatching { rule.waitUntil(WAIT_MS) { keyboardShown() } }.isSuccess
        Log.i(TAG, "keyboard shown=$keyboard")
        SystemClock.sleep(KEYBOARD_SETTLE_MS)
        rule.waitForIdle()
        name("add-port-refused")
        Espresso.closeSoftKeyboard()
        back()
        waitForText(text(R.string.remote_title))
    }

    private fun keyScenes(name: (String) -> Unit) {
        more()
        waitForText(text(R.string.remote_keys))
        rule.onNodeWithText(text(R.string.remote_keys)).performClick()
        waitForText(SPARE_KEY)
        name("keys")
        rule.onNodeWithContentDescription(text(R.string.keys_add)).performClick()
        waitForText(text(R.string.keys_import))
        name("keys-add")
        rule.onNodeWithText(text(R.string.keys_create)).performClick()
        waitForText(text(R.string.create_key_title))
        field(0).performTextInput("bad name")
        waitForText(text(R.string.fail_key_name))
        name("key-create-refused")
        rule.onNodeWithText(text(R.string.cancel)).performClick()
        rule.onNodeWithContentDescription(text(R.string.key_more, USED_KEY)).performClick()
        waitForText(text(R.string.key_delete))
        name("key-more")
        rule.onNodeWithText(text(R.string.key_delete)).performClick()
        waitForText(text(R.string.delete_key_title))
        name("key-delete-used")
        rule.onNodeWithText(text(R.string.cancel)).performClick()
        rule.onNodeWithContentDescription(text(R.string.key_more, USED_KEY)).performClick()
        rule.onNodeWithText(text(R.string.key_copy_public)).performClick()
        waitForText(text(R.string.key_copied_band))
        name("key-copied")
        back()
        waitForText(text(R.string.remote_title))
    }

    private fun inspectScenes(name: (String) -> Unit) {
        rule.onNodeWithText(HOSTS.first()).performClick()
        waitForText(text(R.string.host_check_settings))
        name("host-settings-row")
        rule.onNodeWithText(text(R.string.host_check_settings)).performClick()
        waitForText(text(R.string.inspect_target_heading))
        name("inspect")
        // The command row is the last of a long list: bring it into view first.
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text(R.string.inspect_exec)))
        rule.onNodeWithText(text(R.string.inspect_exec)).performClick()
        waitForText(text(R.string.inspect_exec_ok))
        name("inspect-exec")
        rule.onNodeWithText(text(R.string.cancel)).performClick()
        back()
        back()
        waitForText(text(R.string.remote_title))
    }

    @Test
    fun configPagesInEachLanguage() {
        addHosts()
        for (language in AppLanguage.Listed.entries) {
            LanguageDevice.launch()
            LanguageDevice.choose(language)
            LanguageDevice.awaitScreen(language.tag)
            val name = { scene: String -> shot("config-${language.tag}-$scene") }
            openRemote()
            configScenes(name)
            addScenes(name)
            keyScenes(name)
            inspectScenes(name)
            Espresso.pressBack()
        }
    }

    @Test
    fun aKeyRowWithALargerFont() {
        addHosts()
        fontScale = shell("settings get system font_scale").takeIf { it != "null" && it.isNotEmpty() } ?: "1.0"
        shell("settings put system font_scale $LARGER_FONT")
        LanguageDevice.launch()
        openRemote()
        more()
        waitForText(text(R.string.remote_keys))
        rule.onNodeWithText(text(R.string.remote_keys)).performClick()
        waitForText(SPARE_KEY)
        rule.waitForIdle()
        shot("config-keys-font-$LARGER_FONT")
    }

    private companion object {
        const val PREFIX = "tasty-cfg"
        const val USED_KEY = "tasty-cfg-work-laptop-ed25519"
        const val SPARE_KEY = "tasty-cfg-spare"
        val HOSTS = (1..7).map { "$PREFIX-host-$it" }
        const val LARGER_FONT = "1.3"
        const val WAIT_MS = 15_000L
        const val KEYBOARD_SETTLE_MS = 1_000L
        const val TAG = "RemoteConfigShots"
        const val MENU_TRIES = 5
    }
}
