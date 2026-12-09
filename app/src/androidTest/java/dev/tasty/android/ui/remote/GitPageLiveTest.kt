package dev.tasty.android.ui.remote

import android.content.Context
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.net.AndroidLocalNetworkPermission
import dev.tasty.android.net.AppEvent
import dev.tasty.android.net.KeyVault
import dev.tasty.android.net.LocalNetworkGate
import dev.tasty.android.net.NetworkEntry
import dev.tasty.android.net.SshConnections
import dev.tasty.android.net.SshHandle
import dev.tasty.android.net.SshKeyFixtures
import dev.tasty.android.net.SshKeys
import dev.tasty.android.net.SshOpenBackendNet
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.SshProfiles
import dev.tasty.android.net.SshPromptBroker
import dev.tasty.android.remote.git.DiffLineKind
import dev.tasty.android.remote.git.GitDiff
import dev.tasty.android.remote.git.GitFault
import dev.tasty.android.remote.git.GitOutcome
import dev.tasty.android.remote.git.GitView
import dev.tasty.android.remote.git.ProbeMemory
import dev.tasty.android.remote.git.RepoRefusal
import dev.tasty.android.remote.git.RepoState
import dev.tasty.android.remote.git.StatusRecord
import dev.tasty.android.remote.git.WorktreeValidity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import java.util.concurrent.TimeUnit

/**
 * The Git page against a real SSH server, with no screen: its model over the app's own line. The
 * run names the server with the instrumentation arguments `gitPageHost`, `gitPagePort`,
 * `gitPageUser`, `gitPageKnownHostsHex` (its known hosts line, as hex) and `gitPageRoot` (the test
 * folder on the server, which is not itself in a repository). The server runs commands with a
 * POSIX shell and a Git of 2.36 or later, and accepts the test key [SshKeyFixtures.OPENSSH_PLAIN].
 * Without them every test is skipped.
 *
 * The test folder holds `page`, a repository on `main` with two commits (`first` adds `a.txt`
 * holding "one", `second` adds the line "two"); after them `a.txt` has the line "three" added,
 * and two files are untracked: `new file.txt` ("alpha", "beta", "gamma") and `노트.txt` ("메모").
 * `page-side` is a worktree of it on the branch `side`. `dash` is a repository with one commit
 * and two untracked files named with a dash: `-` ("dash") and `-x` ("dash x"). `mnemonic` and
 * `noprefix` are repositories whose config sets `diff.mnemonicPrefix` and `diff.noprefix` to true;
 * each has one commit adding `b/inner.txt` ("one"), then the line "two" added to it and the
 * untracked file `new file.txt` ("alpha", "beta").
 *
 * Each test has its own entry, SSH folder, key vault, profiles and connections, all ended after it.
 * The logs carry counts and kinds only, never text the server sent.
 */
@RunWith(AndroidJUnit4::class)
class GitPageLiveTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val host = args.getString("gitPageHost")
    private val port = args.getString("gitPagePort")
    private val user = args.getString("gitPageUser")
    private val knownHosts = args.getString("gitPageKnownHostsHex")?.let(::fromHex)
    private val root = args.getString("gitPageRoot")

    private lateinit var dir: File
    private lateinit var vaultAlias: String
    private lateinit var entry: NetworkEntry
    private lateinit var backend: SshOpenBackendNet
    private lateinit var connections: SshConnections
    private lateinit var line: AppGitLine
    private lateinit var profileId: String
    private val pages = mutableListOf<GitPageModel>()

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
        dir = File(context.cacheDir, "git-page-live-${System.nanoTime()}")
        vaultAlias = "tasty-key-vault-git-page-live-${System.nanoTime()}"
        val prompts = SshPromptBroker()
        val gate = LocalNetworkGate(permission, ContextCompat.getMainExecutor(context))
        entry = NetworkEntry.open(File(dir, "keys"), prompts, gate, prompts)
        val vault = KeyVault(File(dir, "vault"), vaultAlias)
        val profiles = SshProfiles(File(dir, "profiles"))
        val folder = entry.sshFolder
        folder.prepare()
        folder.writeConfig("Host $ALIAS\n  HostName $host\n  Port $port\n  User $user\n".toByteArray())
        folder.knownHostsFile.writeText(knownHosts + "\n")
        SshKeys(vault, folder, profiles).importKey(KEY_NAME, SshKeyFixtures.OPENSSH_PLAIN.toByteArray())
        profileId = profiles.add(ALIAS, listOf(KEY_NAME)).id
        backend = SshOpenBackendNet({ entry }, vault, profiles)
        connections = SshConnections(backend, prompts, gate)
        gate.follow(AppEvent.Foreground(1))
        connections.admit()
        line = AppGitLine(connections, profiles, folder, ProbeMemory())
    }

    @After
    fun tearDown() {
        if (!::dir.isInitialized) return
        pages.forEach(GitPageModel::end)
        if (::connections.isInitialized) {
            connections.release(OWNER)
            assertEquals(emptyList<SshHandle>(), connections.openHandles)
        }
        if (::backend.isInitialized) backend.close()
        if (::entry.isInitialized) entry.close()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(vaultAlias)
        dir.deleteRecursively()
        assertFalse(dir.exists())
    }

    private fun path(name: String) = "$root/$name"

    private fun say(
        label: String,
        vararg fields: Pair<String, Any?>,
    ) {
        Log.i(TAG, (listOf(label) + fields.map { "${it.first}=${it.second}" }).joinToString(" "))
    }

    private fun kind(value: Any?): String = value?.javaClass?.simpleName ?: "null"

    private fun page(path: String): GitPageModel = GitPageModel(profileId, path, line).also { pages += it }

    private fun waitFor(
        page: GitPageModel,
        what: (GitPageState) -> Boolean,
    ) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (!what(page.state.value)) {
            val state = page.state.value
            check(System.nanoTime() < until) {
                "timed out; stage ${kind(state.stage)} content ${kind(state.content)} diff ${kind(state.diff?.content)}"
            }
            Thread.sleep(20)
        }
    }

    private fun loaded(page: GitPageModel): GitDiff {
        val diff = checkNotNull(page.state.value.diff)
        return (diff.content as DiffContent.Loaded).diff
    }

    private fun checked(state: GitPageState): Boolean {
        val way = (state.content as? ViewContent.Worktrees)?.way
        return (way as? WorktreeWay.On)?.validity != null || way is WorktreeWay.Off
    }

    // The page shows a view's result or a failure.
    private fun settled(state: GitPageState) =
        state.stage is GitStage.Failed || state.content is ViewContent.Status || state.content is ViewContent.Failed

    private fun failure(content: ViewContent?): String =
        (content as? ViewContent.Failed)?.failure?.fault?.let(::kind) ?: "none"

    @Test
    fun untrackedFilesShowTheirWholeContentAsAddedLines() {
        val git = line.git
        val repo = path("page")
        val top = git.repository(OWNER, profileId, repo) as GitOutcome.Ok
        val worktree = top.value as RepoState.WorkTree
        val status = (git.status(OWNER, profileId, repo) as GitOutcome.Ok).value
        val untracked = status.entries.filter { it.record == StatusRecord.Untracked }
        say("status", "entries" to status.entries.size, "untracked" to untracked.size)
        assertEquals(setOf("new file.txt", "노트.txt"), untracked.map { it.path }.toSet())
        val expected = mapOf("new file.txt" to listOf("alpha", "beta", "gamma"), "노트.txt" to listOf("메모"))
        for (file in untracked) {
            val outcome = git.uncommittedDiff(OWNER, profileId, worktree, file, hasHead = true)
            if (outcome is GitOutcome.Failed) say("failed", "fault" to kind(outcome.fault))
            val diff = (outcome as GitOutcome.Ok).value
            val shown = diff.files.single()
            assertEquals(file.path, shown.filePath)
            val lines = shown.hunks.flatMap { it.lines }
            assertTrue(lines.all { it.kind == DiffLineKind.Addition })
            assertEquals(expected.getValue(file.path), lines.map { it.content })
            assertEquals((1..lines.size).toList(), lines.map { it.newLineno })
        }

        // A file that went away after the list was read is a failure, not an empty diff.
        val gone = untracked.first().copy(path = "gone-${System.nanoTime()}.txt")
        val outcome = git.uncommittedDiff(OWNER, profileId, worktree, gone, hasHead = true)
        assertEquals(GitFault.Exit(1), (outcome as GitOutcome.Failed).fault)
    }

    @Test
    fun filesNamedWithADashShowTheirOwnContent() {
        val git = line.git
        val repo = path("dash")
        val worktree = (git.repository(OWNER, profileId, repo) as GitOutcome.Ok).value as RepoState.WorkTree
        val status = (git.status(OWNER, profileId, repo) as GitOutcome.Ok).value
        val untracked = status.entries.filter { it.record == StatusRecord.Untracked }
        assertEquals(setOf("-", "-x"), untracked.map { it.path }.toSet())
        val expected = mapOf("-" to listOf("dash"), "-x" to listOf("dash x"))
        for (file in untracked) {
            val outcome = git.uncommittedDiff(OWNER, profileId, worktree, file, hasHead = true)
            if (outcome is GitOutcome.Failed) say("failed", "fault" to kind(outcome.fault))
            // A lone `-` read as standard input would give no diff at all.
            val shown = (outcome as GitOutcome.Ok).value.files.single()
            assertEquals(file.path, shown.filePath)
            assertEquals(expected.getValue(file.path), shown.hunks.flatMap { it.lines }.map { it.content })
        }
    }

    @Test
    fun diffPathsAreTheStatusPathsWhateverPrefixesTheRepositorySets() {
        val git = line.git
        for (name in listOf("mnemonic", "noprefix")) {
            val repo = path(name)
            val worktree = (git.repository(OWNER, profileId, repo) as GitOutcome.Ok).value as RepoState.WorkTree
            val status = (git.status(OWNER, profileId, repo) as GitOutcome.Ok).value
            assertEquals(setOf("b/inner.txt", "new file.txt"), status.entries.map { it.path }.toSet())
            val expected = mapOf("b/inner.txt" to listOf("one", "two"), "new file.txt" to listOf("alpha", "beta"))
            for (file in status.entries) {
                val outcome = git.uncommittedDiff(OWNER, profileId, worktree, file, hasHead = true)
                if (outcome is GitOutcome.Failed) say("failed", "repo" to name, "fault" to kind(outcome.fault))
                val shown = (outcome as GitOutcome.Ok).value.files.single()
                assertEquals(file.path, shown.filePath)
                assertEquals(expected.getValue(file.path), shown.hunks.flatMap { it.lines }.map { it.content })
            }
        }
    }

    @Test
    fun thePageOpensOnStatusAndRunsEachView() {
        val page = page(path("page"))
        page.start()
        waitFor(page) { settled(it) }
        val opened = page.state.value
        say("opened", "stage" to kind(opened.stage), "failure" to failure(opened.content))
        assertEquals(GitView.Status, opened.selected)
        assertTrue(opened.head!!.version != null)
        val status = (opened.content as ViewContent.Status).status
        assertEquals("main", status.branch.head)
        assertTrue(status.entries.any { it.path == "a.txt" && it.record == StatusRecord.Changed })

        page.openDiff(DiffTarget.File(status.entries.first { it.path == "new file.txt" }))
        waitFor(page) { it.diff?.content !is DiffContent.Running }
        val added = loaded(page).files.single()
        assertEquals(3, added.hunks.sumOf { it.lines.size })
        page.closeDiff()

        page.select(GitView.Log)
        waitFor(page) { it.content is ViewContent.Log || it.content is ViewContent.Failed }
        val log = (page.state.value.content as ViewContent.Log).log
        assertEquals(listOf("second", "first"), log.entries.map { it.summary })
        page.openDiff(DiffTarget.Commit(log.entries.first()))
        waitFor(page) { it.diff?.content !is DiffContent.Running }
        val commit = loaded(page)
        assertEquals(listOf("a.txt"), commit.files.map { it.filePath })
        page.closeDiff()

        page.select(GitView.Worktrees)
        waitFor(page) {
            val way = (it.content as? ViewContent.Worktrees)?.way
            it.content is ViewContent.Failed || (way as? WorktreeWay.On)?.validity != null || way is WorktreeWay.Off
        }
        val worktrees = page.state.value.content as ViewContent.Worktrees
        say("worktrees", "entries" to worktrees.worktrees.entries.size, "way" to kind(worktrees.way))
        assertEquals(listOf(path("page"), path("page-side")), worktrees.worktrees.entries.map { it.path })
        val validity = (worktrees.way as WorktreeWay.On).validity
        assertEquals(listOf(WorktreeValidity.Folder, WorktreeValidity.Folder), validity)

        page.runAgain()
        waitFor(page) { it.rerunning }
        // The run ends with the list; the folders are checked after it.
        waitFor(page) { !it.rerunning && checked(it) }
        assertTrue(page.state.value.content is ViewContent.Worktrees)
    }

    @Test
    fun aFolderOutsideAnyRepositoryFailsThePage() {
        val page = page(checkNotNull(root))
        page.start()
        waitFor(page) { it.stage is GitStage.Failed || it.stage is GitStage.Ready }
        val failed = page.state.value.stage as GitStage.Failed
        assertEquals(GitFault.Repository(RepoRefusal.NotARepository), failed.failure.fault)
        assertTrue(gitFeedback(failed.failure.fault, GitPlace(QUIET))!!.actions.isEmpty())
    }

    private companion object {
        const val TAG = "GitPageLive"
        const val ALIAS = "git-page"
        const val KEY_NAME = "git-page-live-test"
        val OWNER = SshOwner { }
        val QUIET = FeedbackPlace("", 0) { FeedbackAction.TryAgain }

        fun fromHex(hex: String): String =
            hex
                .chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
                .toString(Charsets.UTF_8)
    }
}
