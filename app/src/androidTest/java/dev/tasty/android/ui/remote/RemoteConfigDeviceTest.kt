package dev.tasty.android.ui.remote

import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.AppNet
import dev.tasty.android.core.SshHostBlock
import dev.tasty.android.net.AndroidLocalNetworkPermission
import dev.tasty.android.net.PassphraseRequest
import dev.tasty.android.net.SshKeyFixtures
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.LanguageDevice
import dev.tasty.android.ui.ScreenShots.shot
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The SSH config, Add host, Keys and settings check pages in the app, from the Remote page on.
 * The sign-in tests use a real SSH server that takes a password, named with the instrumentation
 * arguments `pwHost`, `pwPort`, `pwUser` and `pwPassword`; without them those tests are skipped.
 *
 * The tests write the app's own SSH files, keys and hosts; what was there is put back after each
 * test. The logs carry names and states only, never the server's values.
 */
@RunWith(AndroidJUnit4::class)
class RemoteConfigDeviceTest {
    @get:Rule
    val rule = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val net = AppNet.of(context)
    private val args = InstrumentationRegistry.getArguments()
    private val server =
        listOf("pwHost", "pwPort", "pwUser", "pwPassword")
            .map(args::getString)
            .takeIf { values -> values.all { it != null } }
    private val restore = ArrayDeque<() -> Unit>()

    private fun text(id: Int): String = LanguageDevice.activity().getString(id)

    private fun text(
        id: Int,
        vararg args: Any,
    ): String = LanguageDevice.activity().getString(id, *args)

    @After
    fun putBack() {
        LanguageDevice.reset()
        while (restore.isNotEmpty()) restore.removeLast()()
    }

    /** Keeps SSH config, the known hosts, and takes out the test's hosts and keys afterwards. */
    private fun keepFiles() {
        val folder = net.sshFolder
        folder.prepare()
        val config = folder.readConfig().text
        val known = folder.knownHostsFile.readBytes()
        restore += {
            for (profile in net.profiles.list().filter { it.alias.startsWith(PREFIX) }) {
                net.connections.removeProfile(net.profiles, profile.id)
            }
            for (key in net.keys.names().filter { it.startsWith(PREFIX) }) {
                net.connections.deleteKey(net.profiles, net.keys, key)
            }
            folder.writeConfig(config)
            folder.knownHostsFile.writeBytes(known)
            File(folder.dir, INCLUDED).delete()
        }
    }

    private fun waitForText(
        label: String,
        timeout: Long = WAIT_MS,
    ) {
        rule.waitUntil(timeout) { shown(label) }
    }

    private fun shown(part: String): Boolean =
        rule.onAllNodes(hasText(part, substring = true)).fetchSemanticsNodes().isNotEmpty()

    private fun gone(label: String): Boolean = rule.onAllNodesWithText(label).fetchSemanticsNodes().isEmpty()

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

    /** Opens the page the Remote page's More leads to by [label], or its button on a page without hosts. */
    private fun openFromMore(label: Int) {
        if (gone(text(label))) {
            more()
            waitForText(text(label))
        }
        rule.onNodeWithText(text(label)).performClick()
    }

    /** Types [values] into the text fields on screen, in order. */
    private fun type(vararg values: String) {
        val fields = rule.onAllNodes(hasSetTextAction())
        values.forEachIndexed { index, value -> if (value.isNotEmpty()) fields[index].performTextInput(value) }
    }

    /** The server's values, or the test is skipped. */
    private fun serverValues(): List<String> {
        assumeTrue("no SSH server given", server != null)
        val permission = AndroidLocalNetworkPermission(context)
        if (permission.required() && !permission.granted()) {
            val name = AndroidLocalNetworkPermission.NAME
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, name)
        }
        return checkNotNull(server).map { checkNotNull(it) }
    }

    /** Puts [line] right after the Host line of [alias] in SSH config. */
    private fun addLine(
        alias: String,
        line: String,
    ) {
        val read = net.sshFolder.readConfig()
        val text = String(read.text, Charsets.UTF_8).replace("Host $alias\n", "Host $alias\n    $line\n")
        net.sshFolder.replaceConfig(read.text, text.toByteArray(Charsets.UTF_8))
    }

    /** Checks the host on screen and answers the password or keyboard-interactive question. */
    private fun signIn(password: String): String {
        rule.onNodeWithText(text(R.string.host_check_connection)).performClick()
        waitForText(text(R.string.ssh_host_key_trust), CONNECT_MS)
        rule.onNodeWithText(text(R.string.ssh_host_key_trust)).performClick()
        val sign = text(R.string.ssh_sign_in)
        val send = text(R.string.ssh_send)
        rule.waitUntil(CONNECT_MS) { !gone(sign) || !gone(send) }
        val kind = if (!gone(sign)) "password" else "keyboard-interactive"
        Log.i(TAG, "the server asked by $kind")
        shot("config-$kind-question")
        rule.onAllNodes(hasSetTextAction())[0].performTextInput(password)
        rule.onNodeWithText(if (kind == "password") sign else send).performClick()
        waitForText(text(R.string.host_check_ok), CONNECT_MS)
        return kind
    }

    @Test
    fun anAddedHostOpensItsPageAndSignsInWithAPassword() {
        val (host, port, user, password) = serverValues()
        keepFiles()
        net.sshFolder.knownHostsFile.writeBytes(ByteArray(0))
        LanguageDevice.launch()
        openRemote()
        rule.onNodeWithContentDescription(text(R.string.remote_add_host)).performClick()
        waitForText(text(R.string.add_title))
        type(PASSWORD_HOST, host, user, port)
        shot("config-add-filled")
        rule.onNodeWithText(text(R.string.add_ok)).performClick()
        // Every step ended with the values entered: the new host's page in place of the form.
        waitForText(text(R.string.host_check_connection), CONNECT_MS)
        shot("config-add-opened-host")
        addLine(PASSWORD_HOST, "PreferredAuthentications password")
        assertEquals("password", signIn(password))
        shot("config-password-signed-in")
        // Back goes to the Remote page, not to the form.
        rule.onNodeWithContentDescription(text(R.string.page_back)).performClick()
        waitForText(text(R.string.remote_hosts_heading))
        assertTrue("the form is gone", gone(text(R.string.add_title)))
    }

    @Test
    fun aHostSignsInByKeyboardInteractive() {
        val (host, port, user, password) = serverValues()
        keepFiles()
        net.sshFolder.knownHostsFile.writeBytes(ByteArray(0))
        val read = net.sshFolder.readConfig()
        net.sshFolder.addHost(read.text, SshHostBlock(KI_HOST, host, user, port.toUShort()))
        addLine(KI_HOST, "PreferredAuthentications keyboard-interactive")
        net.profiles.add(KI_HOST)
        LanguageDevice.launch()
        openRemote()
        rule.onNodeWithText(KI_HOST).performClick()
        waitForText(text(R.string.host_check_connection))
        val kind = signIn(password)
        Log.i(TAG, "keyboard-interactive preferred, signed in by $kind")
        assertEquals("keyboard-interactive", kind)
        shot("config-ki-signed-in")
    }

    @Test
    fun aRevokedHostKeyIsRefusedWithItsPlaceUnderDetails() {
        val (host, port, user, password) = serverValues()
        keepFiles()
        val known = net.sshFolder.knownHostsFile
        known.writeBytes(ByteArray(0))
        val read = net.sshFolder.readConfig()
        net.sshFolder.addHost(read.text, SshHostBlock(REVOKED_HOST, host, user, port.toUShort()))
        addLine(REVOKED_HOST, "PreferredAuthentications password")
        net.profiles.add(REVOKED_HOST)
        LanguageDevice.launch()
        openRemote()
        rule.onNodeWithText(REVOKED_HOST).performClick()
        waitForText(text(R.string.host_check_connection))
        signIn(password)
        // Leaving the host ends its connection, so the next check reads known_hosts again.
        rule.onNodeWithContentDescription(text(R.string.page_back)).performClick()
        waitForText(text(R.string.remote_hosts_heading))
        // The key just trusted is marked revoked on its first line.
        val lines = known.readText().lines()
        assertTrue("the trusted key is in known_hosts", lines.first().isNotBlank())
        known.writeText((listOf("@revoked " + lines.first()) + lines.drop(1)).joinToString("\n"))
        // The alias is also in the list of closed sessions now: the host row is the button.
        val row = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        rule.onNode(hasText(REVOKED_HOST, substring = true) and row).performClick()
        waitForText(text(R.string.host_check_connection))
        rule.onNodeWithText(text(R.string.host_check_connection)).performClick()
        waitForText(text(R.string.conn_host_key_rejected), CONNECT_MS)
        waitForText(text(R.string.conn_host_key_rejected_body, text(R.string.conn_host_key_reason_revoked)))
        // Details hold the place only: the words above say the reason.
        assertTrue("Details give the file and line", shown("${known.name}:1"))
        assertTrue("no kind before the place", !shown("revoked: "))
        shot("config-host-key-revoked")
    }

    @Test
    fun aKeyWhosePublicKeyFileCannotBeWrittenIsStoredAndItsStoppedDeleteKeepsTryAgain() {
        keepFiles()
        // A folder in place of the public key file: writing it and deleting it both fail.
        val blocker = File(net.sshFolder.dir, "$STUCK_KEY.pub")
        restore += { blocker.deleteRecursively() }
        File(blocker, "inside").apply { parentFile?.mkdirs() }.writeText("")
        LanguageDevice.launch()
        openRemote()
        openFromMore(R.string.remote_keys)
        waitForText(text(R.string.keys_title))
        rule.waitUntil(WAIT_MS) { gone(text(R.string.keys_loading)) }
        openCreate()
        type(KEY)
        rule.onNodeWithText(text(R.string.create_key_ok)).performClick()
        waitForText(text(R.string.key_created_band, KEY), CONNECT_MS)
        openCreate()
        type(STUCK_KEY)
        rule.onNodeWithText(text(R.string.create_key_ok)).performClick()
        // The key is stored; only its public key file is not, and the band says both.
        waitForText(text(R.string.key_public_not_written), CONNECT_MS)
        assertTrue("the key is stored", STUCK_KEY in net.keys.names())
        waitForText(text(R.string.key_created_band, STUCK_KEY))
        shot("config-key-public-not-written")
        rule.onNodeWithContentDescription(text(R.string.key_more, STUCK_KEY)).performClick()
        rule.onNodeWithText(text(R.string.key_delete)).performClick()
        waitForText(text(R.string.delete_key_title))
        rule.onNodeWithText(text(R.string.delete_key_ok)).performClick()
        val stopped = text(R.string.key_delete_stopped_band, STUCK_KEY, text(R.string.delete_step_public))
        waitForText(stopped, CONNECT_MS)
        // A new key under the name would be the next try's to delete: the name is refused.
        openCreate()
        type(STUCK_KEY)
        waitForText(text(R.string.key_blocked_deleting_band, STUCK_KEY))
        shot("config-key-name-blocked")
        rule.onNodeWithText(text(R.string.cancel)).performClick()
        // Another result does not take the stopped delete's place, nor its Try again.
        rule.onNodeWithContentDescription(text(R.string.key_more, KEY)).performClick()
        rule.onNodeWithText(text(R.string.key_copy_public)).performClick()
        waitForText(text(R.string.key_copied_band))
        assertTrue("the stopped delete's band stays", shown(stopped))
        shot("config-key-stopped-and-copied")
        blocker.deleteRecursively()
        rule.onNodeWithText(text(R.string.btn_try_again)).performClick()
        // Only the public key file was left, and it is gone: the delete ends with nothing to say.
        rule.waitUntil(CONNECT_MS) { gone(stopped) }
        assertTrue("no Try again is left", gone(text(R.string.btn_try_again)))
        assertTrue("the key is gone", STUCK_KEY !in net.keys.names())
    }

    /** Opens the create popup, from the empty page's button or the Add key choices. */
    private fun openCreate() {
        val create = text(R.string.keys_create)
        if (gone(create)) {
            rule.onNodeWithContentDescription(text(R.string.keys_add)).performClick()
            waitForText(create)
        }
        rule.onNodeWithText(create).performClick()
        waitForText(text(R.string.create_key_title))
    }

    @Test
    fun aKeyIsCreatedCopiedAndDeleted() {
        keepFiles()
        LanguageDevice.launch()
        openRemote()
        openFromMore(R.string.remote_keys)
        waitForText(text(R.string.keys_title))
        rule.waitUntil(WAIT_MS) { gone(text(R.string.keys_loading)) }
        openCreate()
        type("bad name")
        waitForText(text(R.string.fail_key_name))
        shot("config-key-name-refused")
        rule.onAllNodes(hasSetTextAction())[0].performTextInput("")
        rule.onNodeWithText(text(R.string.cancel)).performClick()
        openCreate()
        type(KEY)
        rule.onNodeWithText(text(R.string.create_key_ok)).performClick()
        waitForText(text(R.string.key_created_band, KEY), CONNECT_MS)
        shot("config-key-created")
        rule.onNodeWithContentDescription(text(R.string.key_more, KEY)).performClick()
        rule.onNodeWithText(text(R.string.key_copy_public)).performClick()
        waitForText(text(R.string.key_copied_band))
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        var copied = ""
        instrumentation.runOnMainSync {
            copied =
                clipboard.primaryClip
                    ?.getItemAt(0)
                    ?.text
                    ?.toString()
                    .orEmpty()
        }
        assertTrue("an Ed25519 public key line, not '${copied.take(PREFIX_SHOWN)}'", copied.startsWith("ssh-ed25519 "))
        rule.onNodeWithContentDescription(text(R.string.key_more, KEY)).performClick()
        rule.onNodeWithText(text(R.string.key_delete)).performClick()
        waitForText(text(R.string.delete_key_title))
        shot("config-key-delete")
        rule.onNodeWithText(text(R.string.delete_key_ok)).performClick()
        waitForText(text(R.string.key_deleted_band, KEY), CONNECT_MS)
        assertTrue("the key is gone", KEY !in net.keys.names())
        shot("config-key-deleted")
    }

    @Test
    fun aKeyMadeFromTheHostPageCanBeAddedOnceBackOnIt() {
        keepFiles()
        // The host page leads to Keys only while no key is stored at all.
        assumeTrue("keys are stored on the device", net.keys.names().isEmpty())
        val folder = net.sshFolder
        folder.addHost(folder.readConfig().text, SshHostBlock(KEYS_HOST, "box.example", "me", 22u))
        net.profiles.add(KEYS_HOST)
        LanguageDevice.launch()
        openRemote()
        waitForText(KEYS_HOST)
        rule.onNodeWithText(KEYS_HOST).performClick()
        waitForText(text(R.string.host_add_key_no_stored))
        rule.onNodeWithText(text(R.string.host_add_key_no_stored)).performScrollTo().performClick()
        waitForText(text(R.string.keys_title))
        rule.waitUntil(WAIT_MS) { gone(text(R.string.keys_loading)) }
        openCreate()
        type(KEY)
        rule.onNodeWithText(text(R.string.create_key_ok)).performClick()
        waitForText(text(R.string.key_created_band, KEY), CONNECT_MS)
        rule.onNodeWithContentDescription(text(R.string.page_back)).performClick()
        // Back on the host page, which read the stored keys again: Add key offers the new key.
        waitForText(text(R.string.host_add_key))
        rule.waitUntil(WAIT_MS) { gone(text(R.string.host_add_key_no_stored)) }
        rule.onNodeWithText(text(R.string.host_add_key)).performScrollTo().performClick()
        waitForText(text(R.string.host_add_key_popup_title))
        waitForText(KEY)
        shot("config-host-key-made-in-keys")
    }

    @Test
    fun reloadAfterAConflictAsksBeforeTheEditsAreDropped() {
        keepFiles()
        val read = net.sshFolder.readConfig()
        net.sshFolder.replaceConfig(read.text, "# first\n".toByteArray())
        LanguageDevice.launch()
        openRemote()
        openFromMore(R.string.remote_edit_config)
        waitForText("# first")
        rule.onAllNodes(hasSetTextAction())[0].performTextInput("# mine\n")
        // Another writer changes the file under the page.
        val now = net.sshFolder.readConfig()
        net.sshFolder.replaceConfig(now.text, "# other\n".toByteArray())
        rule.onNodeWithContentDescription(text(R.string.config_save)).performClick()
        waitForText(text(R.string.config_conflict_band))
        shot("config-conflict")
        rule.onNodeWithText(text(R.string.btn_reload)).performClick()
        waitForText(text(R.string.discard_title))
        shot("config-reload-discard")
        rule.onNodeWithText(text(R.string.discard_ok)).performClick()
        rule.waitUntil(WAIT_MS) { shown("# other") }
        assertTrue("the edits are gone", !shown("# mine"))
    }

    @Test
    fun aConfigThatIsNotUtf8OpensWithReplacementCharactersAndNoBand() {
        keepFiles()
        val latin1 = "# caf".toByteArray() + byteArrayOf(0xE9.toByte()) + "\nHost x\n".toByteArray()
        net.sshFolder.writeConfig(latin1)
        LanguageDevice.launch()
        openRemote()
        openFromMore(R.string.remote_edit_config)
        rule.waitUntil(WAIT_MS) { shown("caf\uFFFD") }
        assertTrue("no band", gone(text(R.string.config_conflict_band)) && gone(text(R.string.save_failed)))
        shot("config-not-utf8")
    }

    @Test
    fun hostBlocksBecomeHostsOnce() {
        keepFiles()
        val read = net.sshFolder.readConfig()
        net.sshFolder.replaceConfig(read.text, ByteArray(0))
        LanguageDevice.launch()
        openRemote()
        openFromMore(R.string.remote_edit_config)
        waitForText(text(R.string.config_empty_hint))
        rule.onAllNodes(hasSetTextAction())[0].performTextInput(
            "Host $BLOCK_A\n    HostName a.example\nHost $BLOCK_B\n    HostName b.example\nHost $BLOCK_A\n",
        )
        rule.onNodeWithContentDescription(text(R.string.config_save)).performClick()
        waitForText(text(R.string.config_hosts_heading))
        // The alias two blocks use is not available; the other is picked and added.
        waitForText(text(R.string.config_host_same_alias))
        rule.onNodeWithText(BLOCK_B).performClick()
        shot("config-blocks")
        val add = LanguageDevice.activity().resources.getQuantityString(R.plurals.config_add_selected, 1, 1)
        rule.onNodeWithText(add).performClick()
        waitForText(text(R.string.config_add_done))
        shot("config-added")
        // Adding the same block and host again changes nothing.
        val again = net.sshFolder.readConfig()
        net.sshFolder.addHost(again.text, SshHostBlock(BLOCK_B, "b.example", null, null))
        net.profiles.profileFor(BLOCK_B)
        val text = String(net.sshFolder.readConfig().text, Charsets.UTF_8)
        assertEquals("one block", 1, Regex("^Host $BLOCK_B$", RegexOption.MULTILINE).findAll(text).count())
        assertEquals("one host", 1, net.profiles.list().count { it.alias == BLOCK_B })
    }

    @Test
    fun valuesAnIncludedFileSetFirstShowAsDiffering() {
        keepFiles()
        val folder = net.sshFolder
        File(folder.dir, INCLUDED).writeText("Host $DIFFERS_HOST\n    Port 2200\n")
        val read = folder.readConfig()
        folder.replaceConfig(read.text, "Include $INCLUDED\n".toByteArray())
        LanguageDevice.launch()
        openRemote()
        rule.onNodeWithContentDescription(text(R.string.remote_add_host)).performClick()
        waitForText(text(R.string.add_title))
        type(DIFFERS_HOST, "differs.example", "", "22")
        rule.onNodeWithText(text(R.string.add_ok)).performClick()
        waitForText(text(R.string.add_differs_band), CONNECT_MS)
        waitForText("2200")
        shot("config-add-differs")
        rule.onNodeWithText(text(R.string.add_open_host)).performClick()
        waitForText(text(R.string.host_check_connection))
    }

    @Test
    fun aHostBlockPutInAfterTheFormOpenedRefusesTheAlias() {
        keepFiles()
        LanguageDevice.launch()
        openRemote()
        rule.onNodeWithContentDescription(text(R.string.remote_add_host)).performClick()
        waitForText(text(R.string.add_title))
        // Another editor puts the block in after the form read the aliases.
        val read = net.sshFolder.readConfig()
        net.sshFolder.addHost(read.text, SshHostBlock(LATE_HOST, "late.example", null, null))
        type(LATE_HOST, "late.example", "", "")
        rule.onNodeWithText(text(R.string.add_ok)).performClick()
        val reason = text(R.string.add_alias_exists, LATE_HOST)
        val refused = SemanticsMatcher.expectValue(SemanticsProperties.Error, reason)
        rule.waitUntil(WAIT_MS) { rule.onAllNodes(refused).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(hasSetTextAction() and refused).assert(refused)
        assertTrue("the host was not added", net.profiles.list().none { it.alias == LATE_HOST })
    }

    /** Waits until the activity on screen shows a passphrase request, and gives it back. */
    private fun awaitPassphrase(): PassphraseRequest {
        var request: PassphraseRequest? = null
        rule.waitUntil(CONNECT_MS) {
            request =
                LanguageDevice
                    .activity()
                    .passphrases.request.value
            request != null
        }
        return checkNotNull(request)
    }

    @Test
    fun theSettingsCheckGoesOnAfterTheLanguageChanges() {
        keepFiles()
        val read = net.sshFolder.readConfig()
        net.sshFolder.addHost(read.text, SshHostBlock(LOCKED_HOST, "127.0.0.1", "dev", 9u))
        net.keys.importKey(LOCKED_KEY, SshKeyFixtures.OPENSSH_LOCKED.toByteArray())
        net.profiles.add(LOCKED_HOST, listOf(LOCKED_KEY))
        LanguageDevice.launch()
        openRemote()
        rule.onNodeWithText(LOCKED_HOST).performClick()
        waitForText(text(R.string.host_check_settings))
        rule.onNodeWithText(text(R.string.host_check_settings)).performClick()
        // Registering the host unlocks its key: the passphrase is asked while the check reads.
        val asked = awaitPassphrase()
        shot("config-inspect-passphrase")
        LanguageDevice.choose(AppLanguage.Listed.Korean)
        LanguageDevice.awaitScreen(AppLanguage.Listed.Korean.tag)
        assertSame(asked, awaitPassphrase())
        shot("config-inspect-passphrase-after-language")
        asked.answer(LOCKED_PASSPHRASE.toCharArray())
        val korean = LanguageDevice.activity()
        waitForText(korean.getString(R.string.inspect_target_heading), CONNECT_MS)
        waitForText("127.0.0.1")
        shot("config-inspect-after-language")
        SystemClock.sleep(SETTLE_MS)
    }

    private companion object {
        const val TAG = "RemoteConfigDeviceTest"
        const val PREFIX = "tasty-cfg-"
        const val PASSWORD_HOST = "tasty-cfg-password"
        const val KI_HOST = "tasty-cfg-ki"
        const val KEY = "tasty-cfg-key"
        const val KEYS_HOST = "tasty-cfg-keys"
        const val BLOCK_A = "tasty-cfg-a"
        const val BLOCK_B = "tasty-cfg-b"
        const val DIFFERS_HOST = "tasty-cfg-differs"
        const val LATE_HOST = "tasty-cfg-late"
        const val REVOKED_HOST = "tasty-cfg-revoked"
        const val STUCK_KEY = "tasty-cfg-stuck"
        const val LOCKED_HOST = "tasty-cfg-locked"
        const val LOCKED_KEY = "tasty-cfg-locked-key"
        const val LOCKED_PASSPHRASE = "test passphrase"
        const val INCLUDED = "tasty-cfg-included"
        const val WAIT_MS = 15_000L
        const val CONNECT_MS = 60_000L
        const val SETTLE_MS = 1_000L
        const val MENU_TRIES = 5
        const val PREFIX_SHOWN = 12
    }
}
