package dev.tasty.android.ui.remote

import android.content.Context
import android.util.Log
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTouchInput
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.AppNet
import dev.tasty.android.core.ProfileShell
import dev.tasty.android.core.SshHostBlock
import dev.tasty.android.net.ProfilesSetAsideNote
import dev.tasty.android.net.SshKeyFixtures
import dev.tasty.android.net.SshProfiles
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.LanguageDevice
import dev.tasty.android.ui.ScreenShots.shot
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Screenshots of the Tasty menu's Remote row, the Remote page and the host page in each language
 * of the app ([ScreenShots][dev.tasty.android.ui.ScreenShots]), for the review against the design,
 * with the band of a hosts file set aside and a tab's rename popup with its input emptied.
 * The hosts are made up here; the one that is checked points at a closed port of the device
 * itself, so its check fails at once. What the test adds to the app's files is taken out again.
 */
@RunWith(AndroidJUnit4::class)
class RemotePageShotsTest {
    @get:Rule
    val rule = createEmptyComposeRule()

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val net = AppNet.of(context)
    private var config: ByteArray? = null
    private val hostsDir = File(context.filesDir, SshProfiles.DIR_NAME)
    private val hostsFile = File(hostsDir, SshProfiles.FILE_NAME)
    private val hostsBefore = hostsDir.list()?.toSet().orEmpty()
    private val hostsKept = hostsFile.takeIf { it.exists() }?.readBytes()

    @After
    fun putBack() {
        clear()
        config?.let(net.sshFolder::writeConfig)
        // The hosts files the test set aside go, and the hosts file is as before.
        hostsDir.listFiles()?.filter { it.name !in hostsBefore }?.forEach { it.delete() }
        if (hostsKept != null) hostsFile.writeBytes(hostsKept) else hostsFile.delete()
        ProfilesSetAsideNote.take(context)
        LanguageDevice.reset()
    }

    /** Makes the hosts file unusable, so the next read sets it aside and the page says so. */
    private fun spoilHostsFile() {
        ProfilesSetAsideNote.take(context)
        hostsDir.mkdirs()
        hostsFile.writeText("this is not = [toml\n")
    }

    /** Takes the test's hosts and key out of the app's files. */
    private fun clear() {
        for (profile in net.profiles.list().filter { it.alias in ALIASES }) {
            net.connections.removeProfile(net.profiles, profile.id)
        }
        if (KEY in net.keys.names()) net.connections.deleteKey(net.profiles, net.keys, KEY)
    }

    /** Four hosts as the design draws them: one to check, a shell set, a missing key, two problems. */
    private fun addHosts() {
        net.sshFolder.prepare()
        val text = net.sshFolder.readConfig().text
        if (config == null) config = text
        if (BUILD !in String(text)) net.sshFolder.addHost(text, SshHostBlock(BUILD, "127.0.0.1", "dev", 9u))
        if (KEY !in net.keys.names()) net.keys.importKey(KEY, SshKeyFixtures.OPENSSH_PLAIN.toByteArray())
        net.profiles.add(BUILD, listOf(KEY))
        net.profiles.add("nas", shell = ProfileShell.POSIX)
        net.profiles.add("win-dev", listOf(KEY, "retired"), shell = ProfileShell.POWER_SHELL)
        net.profiles.add("lab(old)", listOf("retired"))
    }

    private fun text(id: Int): String = LanguageDevice.activity().getString(id)

    /** Waits until [holds]; what does not come in time leaves a picture and fails with [what]. */
    private fun waitFor(
        what: String,
        holds: () -> Boolean,
    ) {
        try {
            rule.waitUntil(WAIT_MS) { holds() }
        } catch (late: ComposeTimeoutException) {
            shot("remote-late")
            throw AssertionError("not so in time: $what", late)
        }
    }

    private fun waitForText(label: String) {
        waitFor("the text $label is there") { rule.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Checks that the text [label] is on screen with a size, not only in the tree. */
    private fun assertDrawn(label: String) {
        val node = rule.onNodeWithText(label)
        node.assertIsDisplayed()
        val bounds = node.fetchSemanticsNode().boundsInRoot
        assertTrue("$label is drawn: $bounds", bounds.width > 0f && bounds.height > 0f)
    }

    /** The rename popup of a tab with its input emptied, and the label of the new tab button. */
    private fun tabScenes(name: (String) -> Unit) {
        val newTab = text(R.string.tab_new)
        val plus =
            SemanticsMatcher("click label $newTab") { it.config.getOrNull(SemanticsActions.OnClick)?.label == newTab }
        assertTrue("a button says $newTab", rule.onAllNodes(plus).fetchSemanticsNodes().isNotEmpty())
        Log.i(TAG, "the new tab button says $newTab")
        val tab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        rule.onAllNodes(tab)[0].performTouchInput { longClick() }
        waitForText(text(R.string.tab_rename))
        rule.onAllNodesWithText(text(R.string.tab_rename))[0].performClick()
        waitFor("the name input is there") { rule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
        val hint = text(R.string.tab_name)
        // The popup may put the tab's title in after a first clearing: clear until the hint shows.
        waitFor("the emptied input shows $hint") {
            rule.onNode(hasSetTextAction()).performTextClearance()
            rule.onAllNodesWithText(hint, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        name("tab-name-empty")
        rule.onNodeWithText(text(R.string.cancel)).performClick()
        waitFor("the name input is gone") { rule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty() }
    }

    private fun openMenu() {
        val menu = text(R.string.menu_open)
        val button =
            SemanticsMatcher("click label $menu") { it.config.getOrNull(SemanticsActions.OnClick)?.label == menu }
        val remote = text(R.string.menu_remote)
        // A click that comes while the activity is still being made again, or while the keyboard
        // of an earlier test goes, can be lost: let the screen settle and try again.
        repeat(MENU_TRIES) { attempt ->
            if (attempt > 0) LanguageDevice.settle()
            // The keyboard of the rename popup can stay: over it the menu is short and its Remote
            // row out of view, and Back would close the keyboard in place of the menu.
            Espresso.closeSoftKeyboard()
            rule.waitForIdle()
            rule.onNode(button).performClick()
            val shown =
                runCatching {
                    rule.waitUntil(WAIT_MS / MENU_TRIES) {
                        rule.onAllNodesWithText(remote).fetchSemanticsNodes().isNotEmpty()
                    }
                }
            if (shown.isSuccess) {
                if (attempt > 0) Log.i(TAG, "the menu opened on try ${attempt + 1}")
                return
            }
        }
        shot("remote-menu-not-open")
        waitForText(remote)
    }

    private fun openRemote() {
        openMenu()
        rule.onNodeWithText(text(R.string.menu_remote)).performClick()
        waitForText(text(R.string.remote_title))
        rule.waitForIdle()
    }

    private fun more() = rule.onNodeWithContentDescription(text(R.string.page_more)).performClick()

    @Test
    fun remotePagesInEachLanguage() {
        for (language in AppLanguage.Listed.entries) {
            clear()
            LanguageDevice.launch()
            LanguageDevice.choose(language)
            LanguageDevice.awaitScreen(language.tag)
            val name = { scene: String -> shot("remote-${language.tag}-$scene") }

            openMenu()
            name("menu")
            Espresso.pressBack()
            spoilHostsFile()
            openRemote()
            waitForText(text(R.string.remote_profiles_reset_title))
            assertDrawn(text(R.string.remote_hosts_empty_title))
            name("hosts-set-aside")
            rule.onNodeWithContentDescription(text(R.string.btn_dismiss)).performClick()
            waitForText(text(R.string.remote_hosts_empty_title))
            assertDrawn(text(R.string.remote_hosts_empty_title))
            name("hosts-empty")
            Espresso.pressBack()

            addHosts()
            openRemote()
            waitForText("win-dev")
            name("hosts")

            rule.onNodeWithText("win-dev").performClick()
            waitForText(text(R.string.host_check_connection))
            name("host-problems")
            rule.onNodeWithText(text(R.string.host_shell)).performClick()
            waitForText(text(R.string.host_shell_popup_title))
            name("host-shell")
            rule.onNodeWithText("cmd").performClick()
            waitForText(text(R.string.save_done))
            name("host-saved")
            more()
            name("host-more")
            rule.onNodeWithText(text(R.string.host_rename)).performClick()
            waitForText(text(R.string.rename_host_title))
            name("host-rename")
            // The popup's own Cancel and the page's Back: a back key would first close the keyboard.
            rule.onNodeWithText(text(R.string.cancel)).performClick()
            rule.onNodeWithContentDescription(text(R.string.page_back)).performClick()
            waitForText(BUILD)

            rule.onNodeWithText(BUILD).performClick()
            waitForText(text(R.string.host_check_connection))
            rule.onNodeWithText(text(R.string.host_check_connection)).performClick()
            waitForText(text(R.string.host_check_failed))
            name("host-check-failed")
            more()
            rule.onNodeWithText(text(R.string.host_delete)).performClick()
            waitForText(text(R.string.delete_host_title))
            name("host-delete")
            rule.onNodeWithText(text(R.string.delete_host_ok)).performClick()
            waitForText(text(R.string.remote_hosts_heading))
            name("hosts-deleted")
            Espresso.pressBack()
            // Last: a closed input popup can leave the workspace a while before it takes a click.
            tabScenes(name)
        }
    }

    private companion object {
        const val BUILD = "build-box"
        const val KEY = "work"
        val ALIASES = setOf(BUILD, "nas", "win-dev", "lab(old)")
        const val TAG = "RemotePageShotsTest"
        const val WAIT_MS = 15_000L
        const val MENU_TRIES = 5
    }
}
