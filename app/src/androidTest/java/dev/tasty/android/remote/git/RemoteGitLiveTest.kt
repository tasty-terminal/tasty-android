package dev.tasty.android.remote.git

import android.content.Context
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.core.ProfileShell
import dev.tasty.android.net.AndroidLocalNetworkPermission
import dev.tasty.android.net.AppEvent
import dev.tasty.android.net.AppStopReason
import dev.tasty.android.net.KeyVault
import dev.tasty.android.net.LocalNetworkGate
import dev.tasty.android.net.NetworkEntry
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.SshConnections
import dev.tasty.android.net.SshHandle
import dev.tasty.android.net.SshKeyFixtures
import dev.tasty.android.net.SshKeys
import dev.tasty.android.net.SshOpenBackendNet
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.SshProfiles
import dev.tasty.android.net.SshPromptBroker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore

/**
 * The remote Git layer against a real SSH server, with no screen. The run names the server with
 * the instrumentation arguments `gitHost`, `gitUser`, `gitKnownHostsHex` (the known hosts lines of
 * every port, as hex) and `gitRoot` (the folder of the test repositories on the server), and one
 * port per variant: `gitPort` (a POSIX shell with a current Git), `gitPortDash` (commands run by
 * `dash`), `gitPortNoGit` (no `git` on the path), `gitPortTooOld` (Git 2.14), `gitPortNoNulList`
 * (Git 2.35, no `worktree list -z`) and `gitPortOldFsmonitor` (Git 2.25). The server is to accept
 * the test key [SshKeyFixtures.OPENSSH_PLAIN]. Without them every test is skipped.
 *
 * The repositories under `gitRoot`: `repo` (changes of every status kind, a merge, worktrees of
 * every kind, one of them gone), `bare.git`, `notrepo`, `empty` (no commits), `conflict` (an
 * unmerged path), `dubious` (owned by another user), `nested` (`a.txt` and `src/a.txt`, each
 * with a line added after the commit: `root change` and `src change`) and `line\nbreak` (a line
 * break in its name, made as `nested`).
 *
 * Each test has its own entry, SSH folder, key vault, profiles and connections over a folder and a
 * Keystore key of its own, all ended after it. The logs carry counts and kinds only, never text the
 * server sent.
 */
@RunWith(AndroidJUnit4::class)
class RemoteGitLiveTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val host = args.getString("gitHost")
    private val user = args.getString("gitUser")
    private val knownHosts = args.getString("gitKnownHostsHex")?.let(::fromHex)
    private val root = args.getString("gitRoot")
    private val ports =
        Port.entries.associateWith { args.getString(it.argument)?.toIntOrNull() }

    private enum class Port(
        val argument: String,
    ) {
        Current("gitPort"),
        Dash("gitPortDash"),
        NoGit("gitPortNoGit"),
        TooOld("gitPortTooOld"),
        NoNulList("gitPortNoNulList"),
        OldFsmonitor("gitPortOldFsmonitor"),
    }

    private val owner = SshOwner { }
    private lateinit var dir: File
    private lateinit var vaultAlias: String
    private lateinit var entry: NetworkEntry
    private lateinit var profiles: SshProfiles
    private lateinit var backend: SshOpenBackendNet
    private lateinit var connections: SshConnections
    private lateinit var git: RemoteGit
    private lateinit var gitBackend: GitBackend
    private val profileOf = HashMap<Port, String>()

    @Before
    fun setUp() {
        assumeTrue(
            "no Git server given",
            host != null && user != null && knownHosts != null && root != null && ports.values.all { it != null },
        )
        val permission = AndroidLocalNetworkPermission(context)
        if (permission.required() && !permission.granted()) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                AndroidLocalNetworkPermission.NAME,
            )
        }
        dir = File(context.cacheDir, "git-live-${System.nanoTime()}")
        vaultAlias = "tasty-key-vault-git-live-${System.nanoTime()}"
        val prompts = SshPromptBroker()
        val gate = LocalNetworkGate(permission, ContextCompat.getMainExecutor(context))
        entry = NetworkEntry.open(File(dir, "keys"), prompts, gate, prompts)
        val vault = KeyVault(File(dir, "vault"), vaultAlias)
        profiles = SshProfiles(File(dir, "profiles"))
        val folder = entry.sshFolder
        folder.prepare()
        val config =
            Port.entries.joinToString("") { port ->
                "Host ${alias(port)}\n  HostName $host\n  Port ${ports[port]}\n  User $user\n"
            }
        folder.writeConfig(config.toByteArray())
        folder.knownHostsFile.writeText(knownHosts + "\n")
        SshKeys(vault, folder, profiles).importKey(KEY_NAME, SshKeyFixtures.OPENSSH_PLAIN.toByteArray())
        for (port in Port.entries) profileOf[port] = profiles.add(alias(port), listOf(KEY_NAME)).id
        backend = SshOpenBackendNet({ entry }, vault, profiles)
        connections = SshConnections(backend, prompts, gate)
        gate.follow(AppEvent.Foreground(1))
        connections.admit()
        gitBackend = GitBackend.of(connections, profiles, folder)
        git = RemoteGit(gitBackend, ProbeMemory())
    }

    @After
    fun tearDown() {
        if (!::dir.isInitialized) return
        if (::connections.isInitialized) {
            connections.release(owner)
            assertEquals(emptyList<SshHandle>(), connections.openHandles)
        }
        if (::backend.isInitialized) backend.close()
        if (::entry.isInitialized) entry.close()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(vaultAlias)
        dir.deleteRecursively()
        assertFalse(dir.exists())
    }

    private fun alias(port: Port) = "git-${port.name.lowercase()}"

    private fun id(port: Port) = checkNotNull(profileOf[port])

    private fun path(name: String) = "$root/$name"

    private fun say(
        label: String,
        vararg fields: Pair<String, Any?>,
    ) {
        Log.i(TAG, (listOf(label) + fields.map { "${it.first}=${it.second}" }).joinToString(" "))
    }

    private fun kind(value: Any?): String = value?.javaClass?.simpleName ?: "null"

    private fun <T> ok(outcome: GitOutcome<T>): T {
        if (outcome is GitOutcome.Failed) say("failed", "fault" to faultName(outcome.fault))
        return (outcome as? GitOutcome.Ok)?.value ?: throw AssertionError("not ok: ${kind(outcome)}")
    }

    private fun fault(outcome: GitOutcome<*>): GitFault =
        (outcome as? GitOutcome.Failed)?.fault ?: throw AssertionError("not failed: ${kind(outcome)}")

    /** The fault's kind and, for the kinds that carry one, its reason; no remote text. */
    private fun faultName(fault: GitFault): String =
        when (fault) {
            is GitFault.Unavailable -> "Unavailable(${fault.reason})"
            is GitFault.Repository -> "Repository(${fault.reason})"
            is GitFault.Exit -> "Exit(${fault.code})"
            is GitFault.Command -> "Command(${fault.kind})"
            is GitFault.Connection -> "Connection(${kind(fault.cause)})"
            else -> kind(fault)
        }

    private fun ready(port: Port): ProbeResult {
        val outcome = git.probe(owner, id(port))
        if (outcome is ProbeOutcome.Failed) say("probe failed", "fault" to faultName(outcome.fault))
        return (outcome as? ProbeOutcome.Ready)?.result ?: throw AssertionError("probe: ${kind(outcome)}")
    }

    @Test
    fun theFourViewsOfARepository() {
        val repo = path("repo")
        assertEquals(RepoState.WorkTree(repo), ok(git.repository(owner, id(Port.Current), repo)))

        val status = ok(git.status(owner, id(Port.Current), repo))
        say("status", "entries" to status.entries.size, "kinds" to status.entries.map { it.status })
        assertEquals("main", status.branch.head)
        assertTrue(status.entries.any { it.path == "renamed.txt" && it.origPath == "old.txt" })
        assertTrue(status.entries.any { it.path == "새파일.txt" && it.status == FileStatus.Untracked })
        assertFalse(status.truncated)

        val log = ok(git.log(owner, id(Port.Current), repo))
        say("log", "entries" to log.entries.size)
        val head = log.entries.first()
        assertEquals("merge feature", head.summary)
        assertTrue(head.refs.contains("HEAD -> main"))

        val changed = status.entries.first { it.path == "a.txt" }
        val top = RepoState.WorkTree(repo)
        val diff = ok(git.uncommittedDiff(owner, id(Port.Current), top, changed, hasHead = true))
        val hunks = diff.files.single().hunks
        val lines = hunks.flatMap { it.lines }
        assertTrue(lines.any { it.kind == DiffLineKind.Addition && it.content == "changed" })

        val merge = ok(git.commitDiff(owner, id(Port.Current), repo, head.oid))
        assertEquals(listOf("feat.txt"), merge.files.map { it.filePath })

        val worktrees = ok(git.worktrees(owner, id(Port.Current), repo))
        say("worktrees", "entries" to worktrees.entries.size)
        assertFalse(worktrees.lineBreaksAmbiguous)
        assertEquals(repo, worktrees.entries.first().path)
        assertTrue(worktrees.entries.first().isMain)
        assertTrue(worktrees.entries.any { it.locked && it.lockReason == "보관 중" })
    }

    @Test
    fun aDiffFromAFolderBelowTheTopIsOfTheRowsFile() {
        val cur = id(Port.Current)
        val below = path("nested/src")
        val worktree = ok(git.repository(owner, cur, below)) as RepoState.WorkTree
        assertEquals(path("nested"), worktree.toplevel)
        val status = ok(git.status(owner, cur, below))
        assertEquals(listOf("a.txt", "src/a.txt"), status.entries.map { it.path }.sorted())
        for ((file, added) in listOf("src/a.txt" to "src change", "a.txt" to "root change")) {
            val entry = status.entries.first { it.path == file }
            val diff = ok(git.uncommittedDiff(owner, cur, worktree, entry, hasHead = true))
            assertEquals(file, diff.files.single().filePath)
            val hunks = diff.files.single().hunks
            val lines = hunks.flatMap { it.lines }
            assertEquals(listOf(added), lines.filter { it.kind == DiffLineKind.Addition }.map { it.content })
        }
    }

    @Test
    fun aTopWithALineBreakInItsNameIsKeptForTheDiff() {
        val cur = id(Port.Current)
        val top = path("line\nbreak")
        val worktree = ok(git.repository(owner, cur, "$top/src")) as RepoState.WorkTree
        assertEquals(top, worktree.toplevel)
        val status = ok(git.status(owner, cur, "$top/src"))
        val entry = status.entries.first { it.path == "src/a.txt" }
        val diff = ok(git.uncommittedDiff(owner, cur, worktree, entry, hasHead = true))
        assertEquals("src/a.txt", diff.files.single().filePath)
        val hunks = diff.files.single().hunks
        val lines = hunks.flatMap { it.lines }
        assertEquals(listOf("src change"), lines.filter { it.kind == DiffLineKind.Addition }.map { it.content })
    }

    @Test
    fun aWorktreesFolderIsCheckedOverSftp() {
        val repo = path("repo")
        val probe = ready(Port.Current)
        val scheme = (probe.finding.path as Probed.Known).value
        assertEquals(PathScheme.Posix, scheme)
        val list = ok(git.worktrees(owner, id(Port.Current), repo))
        val validity = WorktreeCheck.checkOpening(connections, owner, id(Port.Current), list.entries, scheme)
        say("validity", "values" to validity.map(::kind))
        val names = list.entries.map { it.name }
        val byName = names.zip(validity).toMap()
        assertEquals(WorktreeValidity.Folder, byName["repo"])
        assertEquals(WorktreeValidity.Folder, byName["wt 한글"])
        assertEquals(WorktreeValidity.Missing, byName["wt-gone"])
        assertTrue(list.entries.first { it.name == "wt-gone" }.prunable)
    }

    @Test
    fun theProbesConnectionIsWhereTheCommandsGo() {
        val current = ready(Port.Current)
        val old = ready(Port.TooOld)
        val expected = HostHop(checkNotNull(host), checkNotNull(ports[Port.Current]), user)
        assertEquals(expected, current.connection.target)
        assertEquals(emptyList<HostHop>(), current.connection.jumps)
        assertEquals(gitBackend.configGeneration(), current.connection.configGeneration)
        assertEquals(checkNotNull(ports[Port.TooOld]), old.connection.target.port)
        assertNotEquals(current.connection, old.connection)
        // Each open reached the port of its reading: the versions there differ.
        assertEquals(GitVersion(2, 14, 6), old.finding.version)
        assertTrue(checkNotNull(current.finding.version).supported)
        // A command's own reading gives the same value as its probe's.
        val commands = GitCommands(ShellKind.Posix, PathScheme.Posix, checkNotNull(current.finding.version))
        val text = (commands.status(path("repo")) as CommandBuild.Ok).command.text
        val generation = current.connection.configGeneration
        val read = gitBackend.inspect(owner, id(Port.Current), text, InspectUse.Command, generation)
        assertEquals(Inspected.Value(current.connection), read)
    }

    @Test
    fun dashGivesWhatBashGives() {
        val repo = path("repo")
        val bash = ok(git.status(owner, id(Port.Current), repo))
        val dash = ok(git.status(owner, id(Port.Dash), repo))
        assertEquals(bash.entries, dash.entries)
        val bashLog = ok(git.log(owner, id(Port.Current), repo))
        assertEquals(bashLog.entries, ok(git.log(owner, id(Port.Dash), repo)).entries)
    }

    @Test
    fun noGitIsToldByTheMarker() {
        val probe = ready(Port.NoGit)
        assertEquals(Probed.Known(false), GitUse.gitPresence(probe))
        val status = git.status(owner, id(Port.NoGit), path("repo"))
        assertEquals(GitFault.Unavailable(UnavailableReason.GitMissing), fault(status))
    }

    @Test
    fun pathsGitRefuses() {
        val cur = id(Port.Current)
        assertEquals(RepoState.Refused(RepoRefusal.NotARepository), ok(git.repository(owner, cur, path("notrepo"))))
        assertEquals(RepoState.Refused(RepoRefusal.PathMissing), ok(git.repository(owner, cur, path("missing"))))
        assertEquals(RepoState.Refused(RepoRefusal.UnsafeOwnership), ok(git.repository(owner, cur, path("dubious"))))
        val dubious = git.status(owner, cur, path("dubious"))
        assertEquals(GitFault.Repository(RepoRefusal.UnsafeOwnership), fault(dubious))
    }

    @Test
    fun aBareRepositoryAnEmptyOneAndAConflict() {
        val cur = id(Port.Current)
        assertEquals(RepoState.NoWorkTree(bare = true), ok(git.repository(owner, cur, path("bare.git"))))
        assertTrue(ok(git.log(owner, cur, path("bare.git"))).entries.isNotEmpty())
        assertEquals(GitLog(emptyList(), truncated = false), ok(git.log(owner, cur, path("empty"))))
        val conflict = ok(git.status(owner, cur, path("conflict")))
        assertEquals(listOf(FileStatus.Conflicted), conflict.entries.map { it.status })
    }

    @Test
    fun aSmallDisplayLimitCutsTheOutputAndStopsTheCommand() {
        val probe = ready(Port.Current)
        val commands = GitCommands(ShellKind.Posix, PathScheme.Posix, checkNotNull(probe.finding.version))
        val command = (commands.status(path("repo")) as CommandBuild.Ok).command
        val opened = gitBackend.exec(owner, id(Port.Current), command.text, command.kind.timeLimit)
        val run = GitRun.collect((opened as OpenResult.Opened).value, displayLimit = 200)
        say("cut", "bytes" to run.stdout.size, "end" to kind(run.end), "stop" to run.appStop)
        assertTrue(run.stdoutCut)
        assertEquals(200, run.stdout.size)
        assertEquals(AppStopReason.DisplayLimit, run.appStop)
        assertNull(gitFault(run))
        val parsed = parseStatus(run.stdout, truncated = true, oldGitFsmonitorUnverified = false)
        val status = (parsed as? Parsed.Ok)?.value ?: throw AssertionError(kind(parsed))
        assertTrue(status.truncated)
        assertTrue(status.entries.isNotEmpty())
    }

    @Test
    fun aSmallDisplayLimitCutsADiffIntoAResult() {
        val repo = path("repo")
        val probe = ready(Port.Current)
        val commands = GitCommands(ShellKind.Posix, PathScheme.Posix, checkNotNull(probe.finding.version))
        // The first commit adds every file of the repository: its diff passes the limit.
        val first = ok(git.log(owner, id(Port.Current), repo)).entries.last()
        val command = (commands.commitDiff(repo, first.oid) as CommandBuild.Ok).command
        val opened = gitBackend.exec(owner, id(Port.Current), command.text, command.kind.timeLimit)
        val run = GitRun.collect((opened as OpenResult.Opened).value, displayLimit = 300)
        say("cut diff", "bytes" to run.stdout.size, "end" to kind(run.end), "stop" to run.appStop)
        assertTrue(run.stdoutCut)
        assertEquals(300, run.stdout.size)
        assertEquals(AppStopReason.DisplayLimit, run.appStop)
        assertNull(gitFault(run))
        val parsed = parseDiff(run.stdout, truncated = true)
        val diff = (parsed as? Parsed.Ok)?.value ?: throw AssertionError(kind(parsed))
        assertTrue(diff.truncated)
        assertTrue(diff.files.isNotEmpty())
    }

    @Test
    fun olderGits() {
        val repo = path("repo")
        val tooOld = git.status(owner, id(Port.TooOld), repo)
        assertEquals(GitFault.Unavailable(UnavailableReason.GitTooOld), fault(tooOld))

        val noNul = ok(git.worktrees(owner, id(Port.NoNulList), repo))
        assertTrue(noNul.lineBreaksAmbiguous)
        assertEquals(ok(git.worktrees(owner, id(Port.Current), repo)).entries, noNul.entries)

        val older = ok(git.status(owner, id(Port.OldFsmonitor), repo))
        assertTrue(older.oldGitFsmonitorUnverified)
        assertEquals(ok(git.status(owner, id(Port.Current), repo)).entries, older.entries)

        // The log's options are known to the older versions too.
        val commits = ok(git.log(owner, id(Port.Current), repo)).entries.map { it.oid }
        for (port in listOf(Port.NoNulList, Port.OldFsmonitor)) {
            assertEquals(commits, ok(git.log(owner, id(port), repo)).entries.map { it.oid })
        }
    }

    @Test
    fun aShellSettingChangeProbesAgain() {
        val auto = ready(Port.Current)
        assertEquals(ProfileShell.AUTO, auto.shellSetting)
        val profile = checkNotNull(profiles.get(id(Port.Current)))
        profiles.update(profile.copy(shell = ProfileShell.POSIX))
        val posix = ready(Port.Current)
        assertEquals(ProfileShell.POSIX, posix.shellSetting)
        assertEquals(Probed.Known(ShellKind.Posix), posix.finding.shell)
        assertEquals(auto.finding.git, posix.finding.git)
    }

    private companion object {
        const val TAG = "RemoteGitLive"
        const val KEY_NAME = "git-live-test"

        fun fromHex(hex: String): String =
            hex
                .chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
                .toString(Charsets.UTF_8)
    }
}
