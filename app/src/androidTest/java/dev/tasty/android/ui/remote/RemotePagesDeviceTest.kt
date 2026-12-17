package dev.tasty.android.ui.remote

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.AppNet
import dev.tasty.android.core.ProfileShell
import dev.tasty.android.core.SshHostBlock
import dev.tasty.android.net.AndroidLocalNetworkPermission
import dev.tasty.android.net.PassphraseRequest
import dev.tasty.android.net.ProfilesSetAsideNote
import dev.tasty.android.net.QuestionScreenTest
import dev.tasty.android.net.SshKeyFixtures
import dev.tasty.android.net.SshProfiles
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.LanguageDevice
import dev.tasty.android.ui.ScreenShots.shot
import dev.tasty.android.workspace.WorkspaceViewModel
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
import java.time.Duration

/**
 * The Remote page and the host page in the app, from the Tasty menu on. The connection tests use
 * a real SSH server the run names with the instrumentation arguments `sshHost`, `sshPort` and
 * `sshUser`; it is to accept the test keys [SshKeyFixtures.OPENSSH_PLAIN] and
 * [SshKeyFixtures.OPENSSH_LOCKED]. Without them those tests are skipped.
 *
 * The tests write the app's own SSH files, keys and hosts: a test host block, the test key and a
 * host for it, and an empty known hosts list so the server's key is asked for. What was there is
 * put back after each test. The logs carry names and states only, never the server's values.
 */
@RunWith(AndroidJUnit4::class)
class RemotePagesDeviceTest {
    @get:Rule
    val rule = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val net = AppNet.of(context)
    private val args = InstrumentationRegistry.getArguments()
    private val server =
        listOf("sshHost", "sshPort", "sshUser").map(args::getString).takeIf { values -> values.all { it != null } }
    private val restore = ArrayDeque<() -> Unit>()

    private fun text(id: Int): String = context.getString(id)

    @After
    fun putBack() {
        LanguageDevice.reset()
        while (restore.isNotEmpty()) restore.removeLast()()
    }

    /**
     * Adds the test host for the server the run names, with an empty known hosts list and [key]
     * (the server is to accept it) as the host's key.
     */
    private fun testHost(key: String = SshKeyFixtures.OPENSSH_PLAIN): String {
        assumeTrue("no SSH server given", server != null)
        val (host, port, user) = checkNotNull(server)
        val folder = net.sshFolder
        folder.prepare()
        val known = folder.knownHostsFile.readBytes()
        val config = folder.readConfig().text
        restore += { folder.writeConfig(config) }
        restore += { folder.knownHostsFile.writeBytes(known) }
        folder.knownHostsFile.writeBytes(ByteArray(0))
        folder.addHost(config, SshHostBlock(ALIAS, host, user, port!!.toUShort()))
        net.keys.importKey(KEY, key.toByteArray())
        val profile = net.profiles.add(ALIAS, listOf(KEY))
        hostsListed = true
        restore += {
            net.connections.removeProfile(net.profiles, profile.id)
            net.connections.deleteKey(net.profiles, net.keys, KEY)
        }
        val permission = AndroidLocalNetworkPermission(context)
        if (permission.required() && !permission.granted()) {
            val name = AndroidLocalNetworkPermission.NAME
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, name)
        }
        return profile.id
    }

    private fun waitForText(
        label: String,
        timeout: Long = WAIT_MS,
    ) {
        rule.waitUntil(timeout) { rule.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Opens the Remote page from the Tasty menu. */
    private fun openRemote() {
        val menu = text(R.string.menu_open)
        val button =
            SemanticsMatcher("click label $menu") { it.config.getOrNull(SemanticsActions.OnClick)?.label == menu }
        rule.onNode(button).performClick()
        rule.onNodeWithText(text(R.string.menu_remote)).performClick()
        waitForText(text(R.string.remote_sessions_heading).takeIf { hostsListed } ?: text(R.string.remote_title))
    }

    // Whether the test added a host, so the Remote page lists hosts.
    private var hostsListed = false

    /** Opens the test host's page and starts a check, up to the server's key question. */
    private fun checkUpToTheHostKey() {
        rule.onNodeWithText(ALIAS).performClick()
        waitForText(text(R.string.host_check_connection))
        rule.onNodeWithText(text(R.string.host_check_connection)).performClick()
        waitForText(text(R.string.ssh_host_key_trust), CONNECT_MS)
    }

    /** A disposable server with a single unoccupied Tasty terminal. Never target a working host. */
    @Test
    fun openBothTerminalKindsFromTheSavedHost() {
        assumeTrue(args.getString("isolatedTerminal") == "true")
        testHost(File(context.cacheDir, "terminal-test-key").readText())
        val activity = LanguageDevice.launch()
        val model = rule.runOnIdle { ViewModelProvider(activity)[WorkspaceViewModel::class.java] }
        val original =
            model.snapshot.value.surfaces
                .toSet()
        for (destination in listOf(R.string.host_open_terminal, R.string.host_open_workspaces)) {
            openRemote()
            rule.onNodeWithText(ALIAS).performClick()
            waitForText(text(destination))
            rule.onNodeWithText(text(destination)).performClick()
            if (destination == R.string.host_open_terminal) {
                waitForText(text(R.string.ssh_host_key_trust), CONNECT_MS)
                rule.onNodeWithText(text(R.string.ssh_host_key_trust)).performClick()
            } else {
                val title = checkNotNull(args.getString("isolatedTitle"))
                waitForText(title, CONNECT_MS)
                rule.onNodeWithText(title).performClick()
            }
            rule.waitUntil(CONNECT_MS) { model.snapshot.value.surfaces.size == original.size + 1 }
            val id = (model.snapshot.value.surfaces - original).single().toLong()
            rule.waitUntil(CONNECT_MS) {
                model.statuses.value[id]?.let { !it.connecting } == true
            }
            val surface = rule.runOnIdle { model.session(id) }
            assertTrue(surface.isRemote && surface.status.error == null && !surface.status.exited)
            val grid = checkNotNull(surface.session)
            val marker = System.nanoTime().toString()
            grid.write("printf 'result-%s\\n' '$marker'\r".encodeToByteArray())
            rule.waitUntil(CONNECT_MS) {
                grid.snapshot().lines.any { row -> row.joinToString("") { it.text }.contains("result-$marker") }
            }
            rule.runOnIdle { model.closeSurface(id) }
            rule.waitUntil(CONNECT_MS) { net.connections.openHandles.isEmpty() }
            assertEquals(
                original,
                model.snapshot.value.surfaces
                    .toSet(),
            )
        }
    }

    @Test
    fun theHostPageChecksTheConnectionAndTheRemotePageListsTheClosing() {
        val id = testHost()
        LanguageDevice.launch()
        openRemote()
        shot("remote-hosts")
        checkUpToTheHostKey()
        shot("host-key-question")
        rule.onNodeWithText(text(R.string.ssh_host_key_trust)).performClick()
        waitForText(text(R.string.host_check_ok), CONNECT_MS)
        shot("host-checked-ok")
        assertTrue("the endpoint is noted", id in net.endpoints.all.value)
        Espresso.pressBack()
        // The check closed its session at once: the Remote page lists it as closed here, by the alias.
        waitForText(text(R.string.remote_session_released))
        rule.onAllNodesWithText(ALIAS).fetchSemanticsNodes().let { assertTrue(it.size >= 2) }
        shot("remote-closed-here")
        Log.i(TAG, "closed here listed")
    }

    @Test
    fun aQuestionDuringACheckGoesOnAfterTheActivityIsMadeAgain() {
        testHost()
        LanguageDevice.launch()
        openRemote()
        checkUpToTheHostKey()
        // Another language makes the activity again; the question and the check go on.
        LanguageDevice.choose(AppLanguage.Listed.Korean)
        LanguageDevice.awaitScreen(AppLanguage.Listed.Korean.tag)
        val korean = LanguageDevice.activity()
        val trust = korean.getString(R.string.ssh_host_key_trust)
        waitForText(trust)
        shot("host-key-question-after-language")
        rule.onNodeWithText(trust).performClick()
        waitForText(korean.getString(R.string.host_check_ok), CONNECT_MS)
        shot("host-checked-after-language")
    }

    /** Waits until the activity on screen shows a passphrase request, and gives it back. */
    private fun awaitPassphrase(): PassphraseRequest {
        var request: PassphraseRequest? = null
        rule.waitUntil(CONNECT_MS) {
            val screen = LanguageDevice.activity().passphrases
            request = screen.request.value
            request != null
        }
        return checkNotNull(request)
    }

    @Test
    fun aPassphraseDuringACheckGoesOnAfterTheLanguageChangesAndKeepsItsTime() {
        testHost(SshKeyFixtures.OPENSSH_LOCKED)
        val prompts = net.prompts
        val limit = prompts.timeout
        restore += { prompts.timeout = limit }
        LanguageDevice.launch()
        prompts.timeout = Duration.ofMillis(PASSPHRASE_LIMIT_MS)
        openRemote()
        // The app key is unlocked before the host is reached, so its passphrase comes first.
        rule.onNodeWithText(ALIAS).performClick()
        waitForText(text(R.string.host_check_connection))
        rule.onNodeWithText(text(R.string.host_check_connection)).performClick()
        val asked = awaitPassphrase()
        val askedAt = SystemClock.elapsedRealtime()
        shot("host-passphrase")
        SystemClock.sleep(CHANGE_AFTER_MS)
        // Another language makes the activity again: the same request goes on.
        LanguageDevice.choose(AppLanguage.Listed.Korean)
        LanguageDevice.awaitScreen(AppLanguage.Listed.Korean.tag)
        assertSame(asked, awaitPassphrase())
        shot("host-passphrase-after-language")
        // Not answered, it ends when the time that began before the change runs out.
        rule.waitUntil(PASSPHRASE_LIMIT_MS + WAIT_MS) { net.passphrases.request == null }
        val took = SystemClock.elapsedRealtime() - askedAt
        Log.i(TAG, "passphrase ended after $took ms, limit $PASSPHRASE_LIMIT_MS ms")
        assertTrue("the time went on counting: $took ms", took < PASSPHRASE_LIMIT_MS + CHANGE_AFTER_MS / 2)
        val korean = LanguageDevice.activity()
        waitForText(korean.getString(R.string.conn_cancelled))

        // A trip to the system settings stops the activity for good: note what ends the request.
        rule.onNodeWithText(korean.getString(R.string.host_check_connection)).performClick()
        awaitPassphrase()
        instrumentation.runOnMainSync { korean.localNetwork.openSettings() }
        rule.waitUntil(WAIT_MS) { net.passphrases.request == null }
        SystemClock.sleep(SETTLE_MS)
        Log.i(TAG, "in the settings: request=${net.passphrases.request} background=${net.gate.inBackground}")
        instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        val back = LanguageDevice.activity()
        SystemClock.sleep(SETTLE_MS)
        val again = back.passphrases.request.value
        Log.i(TAG, "back from the settings: background=${net.gate.inBackground} asked again=${again != null}")
        again?.dismiss()
    }

    @Test
    fun aWithdrawnQuestionLeavesTheRemotePage() {
        val activity = LanguageDevice.launch()
        openRemote()
        val asking =
            QuestionScreenTest.askUntilShown(net.prompts, activity.questions) {
                net.prompts.password("me", "example.org")
            }
        try {
            checkNotNull(asking.shown)
            shot("remote-question")
            asking.stop()
            net.prompts.withdraw()
            rule.waitUntil(WAIT_MS) { activity.questions.question.value == null }
            // The page under it stays.
            waitForText(text(R.string.remote_title))
        } finally {
            asking.stop()
            net.prompts.withdraw()
            asking.join()
        }
    }

    @Test
    fun anUnusableHostsFileIsSaidOnceOnTheRemotePage() {
        val dir = File(context.filesDir, SshProfiles.DIR_NAME)
        val file = File(dir, SshProfiles.FILE_NAME)
        val before = dir.list()?.toSet().orEmpty()
        val kept = file.takeIf { it.exists() }?.readBytes()
        restore += {
            dir.listFiles()?.filter { it.name !in before }?.forEach { it.delete() }
            if (kept != null) file.writeBytes(kept) else file.delete()
        }
        ProfilesSetAsideNote.take(context)
        dir.mkdirs()
        file.writeText("this is not = [toml\n")
        LanguageDevice.launch()
        openRemote()
        waitForText(text(R.string.remote_profiles_reset_title))
        shot("remote-hosts-set-aside")
        val moved = dir.list()?.toSet().orEmpty() - before
        assertEquals("one file set aside", 1, moved.size)
        // Closing the band ends it on this page.
        rule.onNodeWithContentDescription(text(R.string.btn_dismiss)).performClick()
        rule.waitForIdle()
        val closed = rule.onAllNodesWithText(text(R.string.remote_profiles_reset_title)).fetchSemanticsNodes()
        assertTrue("the band is closed", closed.isEmpty())
        // Shown once: the next Remote page says nothing.
        Espresso.pressBack()
        openRemote()
        waitForText(text(R.string.remote_hosts_empty_title))
        val band = rule.onAllNodesWithText(text(R.string.remote_profiles_reset_title)).fetchSemanticsNodes()
        assertTrue("the band is not shown again", band.isEmpty())
    }

    @Test
    fun theShellListMarksTheShellInEffectAsSelected() {
        val profile = net.profiles.add(LIST_ALIAS, shell = ProfileShell.POSIX)
        hostsListed = true
        restore += { net.connections.removeProfile(net.profiles, profile.id) }
        LanguageDevice.launch()
        openRemote()
        rule.onNodeWithText(LIST_ALIAS).performClick()
        waitForText(text(R.string.host_shell))
        rule.onNodeWithText(text(R.string.host_shell)).performClick()
        waitForText(text(R.string.host_shell_popup_title))
        rule.onAllNodes(hasText("posix") and isSelected()).assertCountEquals(1)
        rule.onAllNodes(hasText("auto") and isSelected()).assertCountEquals(0)
    }

    private companion object {
        const val TAG = "RemotePagesDeviceTest"
        const val ALIAS = "tasty-device-test"
        const val KEY = "tasty-device-test-key"
        const val LIST_ALIAS = "tasty-device-test-shell"
        const val WAIT_MS = 10_000L
        const val CONNECT_MS = 60_000L
        const val PASSPHRASE_LIMIT_MS = 20_000L
        const val CHANGE_AFTER_MS = 8_000L
        const val SETTLE_MS = 2_000L
    }
}
