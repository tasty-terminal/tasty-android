package dev.tasty.android.ui.remote

import android.content.Context
import android.os.Build
import android.util.Log
import android.view.Choreographer
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.AppNet
import dev.tasty.android.core.SshHostBlock
import dev.tasty.android.net.AndroidLocalNetworkPermission
import dev.tasty.android.net.SshKeyFixtures
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.LanguageDevice
import dev.tasty.android.ui.ScreenShots
import dev.tasty.android.ui.ScreenShots.shot
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Screenshots of the Git page in each language of the app, for the review against the design: the
 * host page's Git row and its path popup, Status, the settings check asking for Status's command,
 * an untracked file's diff, Log, a commit's diff, Worktrees, a folder that is not a repository, a
 * bare repository, a status cut short, a host without Git and an old Git; then the way back to the host page and to the Remote page, and the
 * time large diffs take to show. The pages read the server [GitPageLiveTest] names, with the same
 * instrumentation arguments; without them the test is skipped. Its test folder also holds
 * `page.git`, a bare clone of `page`; `many`, a repository whose untracked files list past the
 * status's display limit; and `big`, a repository with two untracked files, `one-line.txt` (one
 * line of 1 MiB) and `short-lines.txt` (400000 lines of one letter). The arguments
 * `gitPageNoGitPort` and `gitPageOldGitPort` name two more ports of the same server: one where the
 * shell finds no Git, one where `git --version` answers 2.30.2. The hosts, their key and their
 * known hosts lines are put into the app's files here and taken out again.
 */
@RunWith(AndroidJUnit4::class)
class GitPageShotsTest {
    @get:Rule
    val rule = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val host = args.getString("gitPageHost")
    private val port = args.getString("gitPagePort")?.toIntOrNull()
    private val user = args.getString("gitPageUser")
    private val knownHosts = args.getString("gitPageKnownHostsHex")?.let(::fromHex)
    private val root = args.getString("gitPageRoot")
    private val noGitPort = args.getString("gitPageNoGitPort")?.toIntOrNull()
    private val oldGitPort = args.getString("gitPageOldGitPort")?.toIntOrNull()
    private val net = AppNet.of(context)
    private var config: ByteArray? = null
    private var knownHostsKept: ByteArray? = null

    @Before
    fun setUp() {
        assumeTrue(
            "no Git server given",
            host != null && port != null && user != null && knownHosts != null && root != null,
        )
        val permission = AndroidLocalNetworkPermission(context)
        if (permission.required() && !permission.granted()) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                AndroidLocalNetworkPermission.NAME,
            )
        }
    }

    @After
    fun putBack() {
        if (root == null) return
        clear()
        config?.let(net.sshFolder::writeConfig)
        val known = net.sshFolder.knownHostsFile
        knownHostsKept?.let(known::writeBytes) ?: known.delete()
        LanguageDevice.reset()
    }

    private fun clear() {
        for (profile in net.profiles.list().filter { it.alias in ALIASES }) {
            net.connections.removeProfile(net.profiles, profile.id)
        }
        if (KEY in net.keys.names()) net.connections.deleteKey(net.profiles, net.keys, KEY)
    }

    // The hosts of the server's ports that were given, each with its own alias.
    private fun hosts(): Map<String, Int> =
        listOfNotNull(port?.let { ALIAS to it }, noGitPort?.let { NO_GIT to it }, oldGitPort?.let { OLD_GIT to it })
            .toMap()

    private fun addHost() {
        val folder = net.sshFolder
        folder.prepare()
        if (config == null) config = folder.readConfig().text
        for ((alias, at) in hosts()) {
            val text = folder.readConfig().text
            if (alias in String(text)) continue
            folder.addHost(text, SshHostBlock(alias, checkNotNull(host), checkNotNull(user), at.toUShort()))
        }
        val known = folder.knownHostsFile
        if (knownHostsKept == null && known.exists()) knownHostsKept = known.readBytes()
        val kept = knownHostsKept?.let { String(it) }.orEmpty()
        val joint = if (kept.isEmpty() || kept.endsWith("\n")) "" else "\n"
        known.writeText(kept + joint + knownHosts + "\n")
        if (KEY !in net.keys.names()) net.keys.importKey(KEY, SshKeyFixtures.OPENSSH_PLAIN.toByteArray())
        for (alias in hosts().keys) net.profiles.add(alias, listOf(KEY))
    }

    private fun text(id: Int): String = LanguageDevice.activity().getString(id)

    private fun waitForText(
        label: String,
        waitMs: Long = WAIT_MS,
    ) {
        rule.waitUntil(waitMs) { rule.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    // A click through the node's action: a touch can be lost while the keyboard of a popup goes.
    private fun click(node: SemanticsNodeInteraction) {
        rule.waitForIdle()
        node.performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun tap(label: String) {
        val node = rule.onNode(hasText(label) and hasClickAction())
        node.performScrollTo()
        click(node)
    }

    private fun openMenu() {
        val menu = text(R.string.menu_open)
        val button =
            SemanticsMatcher("click label $menu") { it.config.getOrNull(SemanticsActions.OnClick)?.label == menu }
        val remote = text(R.string.menu_remote)
        repeat(MENU_TRIES) { attempt ->
            if (attempt > 0) LanguageDevice.settle()
            rule.waitForIdle()
            rule.onNode(button).performClick()
            val shown =
                runCatching {
                    rule.waitUntil(WAIT_MS / MENU_TRIES) {
                        rule.onAllNodesWithText(remote).fetchSemanticsNodes().isNotEmpty()
                    }
                }
            if (shown.isSuccess) return
        }
        waitForText(remote)
    }

    private fun back() = click(rule.onNodeWithContentDescription(text(R.string.page_back)))

    private fun profileOf(alias: String): String {
        val profile = net.profiles.list().first { it.alias == alias }
        return profile.id
    }

    /** The app in [language] on the Remote page, the hosts added. */
    private fun remotePage(language: AppLanguage.Listed) {
        clear()
        addHost()
        LanguageDevice.launch()
        LanguageDevice.choose(language)
        LanguageDevice.awaitScreen(language.tag)
        openMenu()
        click(rule.onNodeWithText(text(R.string.menu_remote)))
        waitForText(ALIAS)
    }

    private fun openHost(alias: String) {
        click(rule.onNodeWithText(alias))
        waitForText(text(R.string.host_open_git))
        rule.onNodeWithText(text(R.string.host_open_git)).performScrollTo()
    }

    /** From the host page: the Git row, its path popup with [path] typed, then Open. */
    private fun openGit(
        path: String,
        name: ((String) -> Unit)? = null,
    ) {
        tap(text(R.string.host_open_git))
        waitForText(text(R.string.git_path_title))
        // The popup may set its field after a first input: put the path in until it shows.
        rule.waitUntil(WAIT_MS) {
            rule.onNode(hasSetTextAction()).performTextReplacement(path)
            rule.onAllNodes(hasSetTextAction() and hasText(path)).fetchSemanticsNodes().isNotEmpty()
        }
        name?.invoke("git-path")
        // The keyboard's action key confirms, as Open does.
        rule.onNode(hasSetTextAction()).performImeAction()
        rule.waitUntil(WAIT_MS) { rule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun gitPagesInEachLanguage() {
        val repo = "$root/page"
        for (language in AppLanguage.Listed.entries) {
            remotePage(language)
            val name = { scene: String -> shot("git-${language.tag}-$scene") }
            openHost(ALIAS)
            name("host-git-row")

            openGit(repo, name)
            waitForText("new file.txt")
            name("status")
            checkCommand(repo)
            name("check-command")
            closeCheck()
            waitForText("new file.txt")
            tap("new file.txt")
            waitForText(text(R.string.git_diff_uncommitted))
            waitForText("alpha")
            name("diff-untracked")
            back()

            waitForText(text(R.string.git_view_log))
            tap(text(R.string.git_view_log))
            waitForText("second")
            name("log")
            tap("second")
            waitForText("a.txt")
            name("diff-commit")
            back()

            waitForText(text(R.string.git_view_worktrees))
            tap(text(R.string.git_view_worktrees))
            val count = LanguageDevice.activity().resources.getQuantityString(R.plurals.git_wt_count, 2, 2)
            waitForText(count)
            waitForText("$root/page-side")
            // The folders are checked after the list: the shot shows the rows once they are.
            val unchecked =
                LanguageDevice.activity().getString(R.string.git_wt_explorer_off, text(R.string.cross_not_checked))
            rule.waitUntil(WAIT_MS) { rule.onAllNodesWithText(unchecked).fetchSemanticsNodes().isEmpty() }
            name("worktrees")
            back()

            waitForText(text(R.string.host_open_git))
            openGit(checkNotNull(root))
            waitForText(text(R.string.git_not_repo_title))
            name("not-repo")
            back()

            waitForText(text(R.string.host_open_git))
            openGit("$root/page.git")
            waitForText(text(R.string.git_off_status_bare))
            waitForText("second")
            name("bare")
            back()

            waitForText(text(R.string.host_open_git))
            if (roomForLargeOutput("the status cut short")) {
                openGit("$root/many")
                // Megabytes of status come and are read before the band: more than a page's usual wait.
                waitForText(text(R.string.git_cut_band), BIG_WAIT_MS)
                name("status-cut")
                back()
                waitForText(text(R.string.host_open_git))
            }
            back()
            waitForText(ALIAS)

            if (noGitPort != null) {
                openHost(NO_GIT)
                openGit(repo)
                waitForText(text(R.string.git_missing_title))
                name("git-missing")
                back()
                waitForText(text(R.string.host_open_git))
                back()
                waitForText(ALIAS)
            }
            if (oldGitPort != null) {
                openHost(OLD_GIT)
                openGit(repo)
                waitForText(LanguageDevice.activity().getString(R.string.git_old_band, OLD_VERSION))
                waitForText("new file.txt")
                name("status-old")
                back()
                waitForText(text(R.string.host_open_git))
                back()
                waitForText(ALIAS)
            }
            back()
        }
    }

    /** From the Git page: its settings check action, on, opens the settings check asking for the page's command. */
    private fun checkCommand(repo: String) {
        val action = rule.onNodeWithContentDescription(text(R.string.git_check_command))
        action.assertIsEnabled()
        click(action)
        waitForText(text(R.string.inspect_title))
        rule.waitUntil(WAIT_MS) {
            rule.onAllNodes(hasSetTextAction() and hasText(repo, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Leaves Check a command unsent and the settings check, back to the Git page. */
    private fun closeCheck() {
        click(rule.onNode(hasText(text(R.string.cancel)) and hasClickAction()))
        rule.waitUntil(WAIT_MS) { rule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty() }
        back()
    }

    @Test
    fun theSettingsCheckActionAsksForTheCommandOfTheView() {
        remotePage(AppLanguage.Listed.English)
        openHost(ALIAS)
        val repo = "$root/page"
        openGit(repo)
        waitForText("new file.txt")
        checkCommand(repo)
        val field = rule.onNode(hasSetTextAction()).fetchSemanticsNode()
        val command =
            field.config
                .getOrNull(SemanticsProperties.EditableText)
                ?.text
                .orEmpty()
        assertTrue("the Status command, not '$command'", " status " in command && repo in command)
        closeCheck()
        waitForText("new file.txt")
        // The settings check the host page opens asks for no command until Check a command is pressed.
        back()
        tap(text(R.string.host_check_settings))
        // Check a command is the last row, below the screen until the list scrolls to it.
        rule.waitUntil(WAIT_MS) { rule.onAllNodes(hasScrollToKeyAction()).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(hasScrollToKeyAction()).performScrollToKey("exec")
        waitForText(text(R.string.inspect_exec))
        rule.waitForIdle()
        assertTrue(rule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun theHostPageKeepsItsCheckUnderTheGitPage() {
        remotePage(AppLanguage.Listed.English)
        openHost(ALIAS)
        tap(text(R.string.host_check_connection))
        waitForText(text(R.string.host_check_ok))
        openGit("$root/page")
        waitForText("new file.txt")
        back()
        waitForText(text(R.string.host_open_git))
        // The host page is where it was, its check done.
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithText(text(R.string.host_check_ok)).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun goToRemotePassesTheHostThatIsGone() {
        remotePage(AppLanguage.Listed.English)
        openHost(ALIAS)
        openGit("$root/page")
        waitForText("new file.txt")
        val id = profileOf(ALIAS)
        net.connections.removeProfile(net.profiles, id)
        click(rule.onNodeWithContentDescription(text(R.string.git_reload)))
        waitForText(text(R.string.btn_go_remote))
        tap(text(R.string.btn_go_remote))
        // Go to Remote leads to the Remote page, not to the page of the host that is gone.
        waitForText(text(R.string.remote_title))
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithText(text(R.string.conn_profile_gone_title)).fetchSemanticsNodes().isEmpty())
    }

    // Waits until a row of [label] can be pressed: the checks behind it have answered.
    private fun waitForEnabled(label: String) {
        rule.waitUntil(WAIT_MS) {
            rule.onAllNodes(hasText(label) and hasClickAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    // The folder Explorer shows, in its title row.
    private fun waitForFolder(folder: String) = waitForText(folder)

    @Test
    fun explorerAndGitOpenEachOtherAndBackKeepsTheFolder() {
        remotePage(AppLanguage.Listed.English)
        openHost(ALIAS)
        openGit("$root/page")
        waitForText("new file.txt")
        tap(text(R.string.git_view_worktrees))
        // A worktree row opens Explorer at its path once its folder was found.
        waitForEnabled("$root/page-side")
        shot("cross-en-worktrees")
        tap("$root/page-side")
        waitForFolder("$root/page-side")
        waitForText(text(R.string.explorer_open_git))
        waitForText("a.txt")
        // The Git row of the folder turns on once the host is checked.
        waitForEnabled(text(R.string.explorer_open_git))
        shot("cross-en-explorer-worktree")

        // Up, then into a folder below: one more step for Back.
        click(rule.onNodeWithContentDescription(text(R.string.explorer_up)))
        waitForFolder(checkNotNull(root))
        // The title moves first; the row shows once the folder was read.
        waitForEnabled("page")
        tap("page")
        waitForFolder("$root/page")
        waitForText("new file.txt")
        waitForEnabled(text(R.string.explorer_open_git))
        tap(text(R.string.explorer_open_git))
        // The Git page of the same host at that folder.
        waitForText(text(R.string.git_view_worktrees))
        waitForText("new file.txt")
        shot("cross-en-git-from-explorer")
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithText(text(R.string.explorer_open_git)).fetchSemanticsNodes().isEmpty())

        // Back: Explorer shows the folder it showed, not its first one.
        back()
        waitForText(text(R.string.explorer_open_git))
        waitForFolder("$root/page")
        waitForText("new file.txt")
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithText("$root/page-side").fetchSemanticsNodes().isEmpty())
        shot("cross-en-explorer-back")
        // Back again goes through the folders it showed, then to the Git page it came from.
        back()
        waitForFolder(checkNotNull(root))
        back()
        waitForFolder("$root/page-side")
        back()
        // The Git page shows as it was: its Worktrees view with the rows checked, not its status read anew.
        waitForText(text(R.string.git_view_worktrees))
        rule.waitForIdle()
        assertTrue(rule.onAllNodes(hasText("$root/page-side") and isEnabled()).fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodesWithText("new file.txt").fetchSemanticsNodes().isEmpty())

        // Explorer closed, the same row opens a new one at the worktree, not a folder shown before.
        tap("$root/page-side")
        waitForFolder("$root/page-side")
        waitForText("a.txt")
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithText("new file.txt").fetchSemanticsNodes().isEmpty())
        back()
        waitForText(text(R.string.git_view_worktrees))
    }

    @Test
    fun explorerSaysWhyItsFolderDoesNotOpenInGit() {
        assumeTrue("no port without Git given", noGitPort != null)
        remotePage(AppLanguage.Listed.English)
        openHost(NO_GIT)
        tap(text(R.string.host_open_explorer))
        waitForText(text(R.string.explorer_open_git))
        // The host was checked: its shell finds no Git.
        waitForText(text(R.string.cross_no_git))
        shot("cross-en-explorer-no-git")
        rule.waitForIdle()
        rule.onNode(hasText(text(R.string.explorer_open_git)) and hasClickAction()).assertIsNotEnabled()
    }

    /** Counts the longest wait between two frames while it runs: how long the main thread was held. */
    private class FrameGaps : Choreographer.FrameCallback {
        @Volatile var longestMs = 0L

        @Volatile var running = true
        private var last = 0L

        override fun doFrame(frameTimeNanos: Long) {
            if (last != 0L) longestMs = maxOf(longestMs, (frameTimeNanos - last) / 1_000_000)
            last = frameTimeNanos
            if (running) Choreographer.getInstance().postFrameCallback(this)
        }
    }

    // Opens the untracked [file]'s diff and measures the time to its first lines, the longest frame
    // gap meanwhile and the Java heap in use after it; the line goes to [into] at once.
    private fun measureDiff(
        file: String,
        header: String,
        into: File,
    ) {
        waitForText(file)
        val runtime = Runtime.getRuntime()
        val heapBefore = runtime.totalMemory() - runtime.freeMemory()
        val gaps = FrameGaps()
        instrumentation.runOnMainSync { Choreographer.getInstance().postFrameCallback(gaps) }
        val start = System.nanoTime()
        tap(file)
        rule.waitUntil(BIG_WAIT_MS) {
            rule.onAllNodes(hasText(header, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        val shownMs = (System.nanoTime() - start) / 1_000_000
        rule.waitForIdle()
        gaps.running = false
        val heapAfter = runtime.totalMemory() - runtime.freeMemory()
        back()
        val heap = "heap_before_mib=${heapBefore shr 20} heap_after_mib=${heapAfter shr 20}"
        val line =
            "$file shown_ms=$shownMs longest_frame_gap_ms=${gaps.longestMs} $heap " +
                "heap_max_mib=${runtime.maxMemory() shr 20}"
        into.appendText(line + "\n")
    }

    // Whether the heap can hold output read to the display limit; a heap smaller than any device's
    // (some emulator runs give 16 MiB) is logged and the large output left out.
    private fun roomForLargeOutput(what: String): Boolean {
        val maxMib = Runtime.getRuntime().maxMemory() shr 20
        val room = maxMib >= LARGE_OUTPUT_HEAP_MIB
        if (!room) Log.i(TAG, "$what left out: heap limit $maxMib MiB is under $LARGE_OUTPUT_HEAP_MIB MiB")
        return room
    }

    @Test
    fun largeDiffsShowTheirFirstLines() {
        assumeTrue("heap under $LARGE_OUTPUT_HEAP_MIB MiB", roomForLargeOutput("the large diffs"))
        remotePage(AppLanguage.Listed.English)
        openHost(ALIAS)
        openGit("$root/big")
        val dir = File(checkNotNull(context.getExternalFilesDir(null)), ScreenShots.DIR).apply { mkdirs() }
        val into = File(dir, "api${Build.VERSION.SDK_INT}-big-diff.txt").apply { writeText("") }
        measureDiff("one-line.txt", "@@ -0,0 +1 @@", into)
        measureDiff("short-lines.txt", "@@ -0,0 +1,400000 @@", into)
    }

    private companion object {
        const val ALIAS = "git-shots"
        const val NO_GIT = "git-shots-nogit"
        const val OLD_GIT = "git-shots-old"
        val ALIASES = setOf(ALIAS, NO_GIT, OLD_GIT)
        const val OLD_VERSION = "2.30.2"
        const val BIG_WAIT_MS = 120_000L
        const val LARGE_OUTPUT_HEAP_MIB = 64L
        const val TAG = "GitPageShotsTest"
        const val KEY = "git-shots-key"
        const val WAIT_MS = 30_000L
        const val MENU_TRIES = 5

        fun fromHex(hex: String): String =
            hex
                .chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
                .toString(Charsets.UTF_8)
    }
}
