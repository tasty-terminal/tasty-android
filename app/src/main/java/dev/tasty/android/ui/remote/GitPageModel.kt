package dev.tasty.android.ui.remote

import androidx.annotation.WorkerThread
import dev.tasty.android.AppNet
import dev.tasty.android.core.ProfileShell
import dev.tasty.android.core.SshFileException
import dev.tasty.android.net.AppStopReason
import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.AttemptStatus
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.Registered
import dev.tasty.android.net.ReopenReason
import dev.tasty.android.net.SshConnections
import dev.tasty.android.net.SshDiagnosis
import dev.tasty.android.net.SshFolder
import dev.tasty.android.net.SshNotice
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.SshProfiles
import dev.tasty.android.net.StopReason
import dev.tasty.android.remote.git.Availability
import dev.tasty.android.remote.git.CommandKind
import dev.tasty.android.remote.git.ConnectionValue
import dev.tasty.android.remote.git.ExecSource
import dev.tasty.android.remote.git.GitBackend
import dev.tasty.android.remote.git.GitCommands
import dev.tasty.android.remote.git.GitDiff
import dev.tasty.android.remote.git.GitFault
import dev.tasty.android.remote.git.GitLog
import dev.tasty.android.remote.git.GitOutcome
import dev.tasty.android.remote.git.GitStatus
import dev.tasty.android.remote.git.GitUse
import dev.tasty.android.remote.git.GitView
import dev.tasty.android.remote.git.GitWorktrees
import dev.tasty.android.remote.git.LogEntry
import dev.tasty.android.remote.git.PathScheme
import dev.tasty.android.remote.git.ProbeMemory
import dev.tasty.android.remote.git.ProbeOutcome
import dev.tasty.android.remote.git.ProbeResult
import dev.tasty.android.remote.git.Probed
import dev.tasty.android.remote.git.RemoteGit
import dev.tasty.android.remote.git.RemoteShell
import dev.tasty.android.remote.git.RepoState
import dev.tasty.android.remote.git.RunOutput
import dev.tasty.android.remote.git.ShellKind
import dev.tasty.android.remote.git.StatusEntry
import dev.tasty.android.remote.git.UnavailableReason
import dev.tasty.android.remote.git.WorktreeCheck
import dev.tasty.android.remote.git.WorktreeEntry
import dev.tasty.android.remote.git.WorktreeValidity
import dev.tasty.android.remote.git.allows
import dev.tasty.android.remote.git.gitPathOf
import dev.tasty.android.remote.git.sftpPathOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uniffi.tasty_net.SshPurposeInput
import java.time.Duration

/** The views of the switch, in its order; the diff is a page of its own. */
val SWITCH_VIEWS = listOf(GitView.Status, GitView.Log, GitView.Worktrees)

/** The head of the Git page: the shell in effect and how it was settled, and the Git version. */
data class GitHead(
    val shell: ShellKind,
    /** The user set the shell; otherwise the probe detected it. */
    val set: Boolean,
    val version: String?,
)

/** Why a view of the switch is off. */
enum class ViewOff {
    /** The repository has no work tree (bare). */
    NoWorkTree,

    /** This Git cannot list worktrees. */
    WorktreesUnsupported,

    /** The shell cannot carry the view's output. */
    ShellCannotCarry,
}

/** What is in progress while the page or a view waits for its command. */
data class Pending(
    /** The open is in line behind [ahead]; null while it opens or runs. */
    val ahead: AttemptInfo? = null,
    /** The open is in line at all (behind another attempt, or between two). */
    val queued: Boolean = false,
)

/** A failure to show, with the raw output of the command that failed, when one ran. */
data class GitFailure(
    val fault: GitFault,
    val run: RunOutput? = null,
    /** The time limit of the command that failed, for its words. */
    val kind: CommandKind? = null,
)

/** Whether a worktree row may open Explorer: the shared conditions, then each row's own. */
sealed interface WorktreeWay {
    /** The shared conditions are not known yet. */
    data object NotChecked : WorktreeWay

    /** A shared condition does not hold; no row opens. */
    data class Off(
        val reason: UnavailableReason,
    ) : WorktreeWay

    /** The shared conditions hold; [validity] is each row's check, null while it runs. */
    data class On(
        val validity: List<WorktreeValidity>?,
    ) : WorktreeWay
}

/** What a view shows. */
sealed interface ViewContent {
    data class Running(
        val pending: Pending = Pending(),
    ) : ViewContent

    data class Status(
        val status: GitStatus,
    ) : ViewContent

    data class Log(
        val log: GitLog,
    ) : ViewContent

    data class Worktrees(
        val worktrees: GitWorktrees,
        val way: WorktreeWay,
    ) : ViewContent

    data class Failed(
        val failure: GitFailure,
    ) : ViewContent
}

/** Where the page is, before its views exist or in place of them. */
sealed interface GitStage {
    /** Connecting for the probe. */
    data class Opening(
        val pending: Pending = Pending(),
    ) : GitStage

    /** The probe runs: the shell, the path style and Git are being detected. */
    data object Detecting : GitStage

    /** The page cannot show views: [failure] says why. */
    data class Failed(
        val failure: GitFailure,
    ) : GitStage

    /** The views: the repository's [repo] state. */
    data class Ready(
        val repo: RepoState,
    ) : GitStage
}

/** What the diff page shows: the file or commit it opened, and its diff. */
data class DiffPage(
    val target: DiffTarget,
    val content: DiffContent,
)

/** What a diff page opened from. */
sealed interface DiffTarget {
    /** A status row: that file's uncommitted changes. */
    data class File(
        val entry: StatusEntry,
    ) : DiffTarget

    /** A log row: that commit's changes. */
    data class Commit(
        val entry: LogEntry,
    ) : DiffTarget
}

sealed interface DiffContent {
    data class Running(
        val pending: Pending = Pending(),
    ) : DiffContent

    data class Loaded(
        val diff: GitDiff,
    ) : DiffContent

    data class Failed(
        val failure: GitFailure,
    ) : DiffContent
}

/**
 * What the Git page shows. [rerunning] is a run again of the selected view, which stays while it
 * runs. [noNetwork] says no network is there: a view that stays has its band, and Reconnect is off
 * until one is back. [networkBack] says a network came back after a connection closed for want of
 * one. [maybeLost] is the hint over a view that another session of the host was lost since.
 */
data class GitPageState(
    val stage: GitStage = GitStage.Opening(),
    val head: GitHead? = null,
    val selected: GitView? = null,
    val off: Map<GitView, ViewOff> = emptyMap(),
    val content: ViewContent? = null,
    val rerunning: Boolean = false,
    val noNetwork: Boolean = false,
    val networkBack: Boolean = false,
    val maybeLost: Boolean = false,
    val diff: DiffPage? = null,
) {
    /** No connection is there to act on: Run again is off until Reconnect. */
    val dead: Boolean
        get() = lost(stage) || (content as? ViewContent.Failed)?.failure?.fault == GitFault.SessionLost

    /** A failure's Reconnect can be pressed: not while no network is there. */
    val reconnectOn: Boolean get() = !noNetwork

    /**
     * Run again can run: a view is selected and a connection is there, and a view that failed
     * for the network's sake asks for Reconnect, so Run again waits as that button does.
     */
    val canRunAgain: Boolean
        get() =
            stage is GitStage.Ready && selected != null && !dead && !rerunning &&
                (reconnectOn || !asksReconnect((content as? ViewContent.Failed)?.failure?.fault))

    private fun lost(stage: GitStage) = (stage as? GitStage.Failed)?.failure?.fault == GitFault.SessionLost
}

/** A failure the network ended, whose words offer Reconnect ([gitFeedback]). */
private fun asksReconnect(fault: GitFault?): Boolean {
    val stop = (fault as? GitFault.Stopped)?.reason
    val close = (fault as? GitFault.Closed)?.reason
    return stop == StopReason.NetworkLost || stop == StopReason.NetworkChanged ||
        close == CloseReason.NetworkLost || close == CloseReason.NetworkChanged
}

/** One open the page waits on: its place in line and how to stop it. */
interface GitAttempt {
    val status: StateFlow<AttemptStatus>

    fun cancel()

    fun cancelAhead(ahead: AttemptInfo)
}

/**
 * An owner that hears of each open its Git commands make, so the page can show the line and stop
 * the open or the command. The app's Git backend tells an owner that is one.
 */
interface GitAttemptWatch {
    /** An open began. */
    fun started(attempt: GitAttempt)

    /** The open gave its command; [stop] stops it. */
    fun opened(stop: (AppStopReason) -> Unit)
}

/** What the Git page needs of the app, so its rules can be tested with a fake. */
interface GitLine {
    val git: RemoteGit

    /** The connection value of the profile's SFTP session, as the configuration reads now. */
    @WorkerThread
    fun sftpValue(
        owner: GitPageModel,
        profileId: String,
    ): ConnectionValue?

    /** Checks whether each worktree's folder is there, over an SFTP session it closes at once. */
    @WorkerThread
    fun checkWorktrees(
        owner: GitPageModel,
        profileId: String,
        entries: List<WorktreeEntry>,
        scheme: PathScheme?,
    ): List<WorktreeValidity>

    /** Releases [owner]: its attempts stop. */
    @WorkerThread
    fun release(owner: GitPageModel)

    fun foreground(): Boolean
}

/**
 * The Git page of the profile [profileId] at the path the user gave ([path]): it detects the
 * shell and Git, checks the path, opens on Status (or Log when Status is off), and runs the view the
 * user picks. It is the page's owner ([ScreenOwner]), lives as long as the page, also across a
 * recreation of the activity, and [end] releases it.
 *
 * One command runs at a time: a new run stops the one before, and a result that comes back after
 * a newer run began is dropped. A connection the app closed in the background opens again once
 * when the app comes back, running the selected view again. A cancel while the page opens closes
 * the page ([closed]) with no band: from the start until the first view's command opens, its wait
 * for the host's registration and for its turn included. A cancel that comes between two steps
 * stops the next one as it starts, and a command that opens after it is stopped at once. A cancel
 * under a view once its command runs, or after a run again or another view, leaves the view's
 * cancelled state.
 */
class GitPageModel(
    private val profileId: String,
    private val path: String,
    private val line: GitLine,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : ScreenOwner,
    GitAttemptWatch {
    override val kind = OwnerKind.Git

    private val shown = MutableStateFlow(GitPageState())

    /** What the page shows now. */
    val state: StateFlow<GitPageState> = shown.asStateFlow()

    private val closing = MutableStateFlow(false)

    /** True once a cancel while opening closed the page: the screen goes back. */
    val closed: StateFlow<Boolean> = closing.asStateFlow()

    // Guarded by this.
    private var turn = 0L
    private var probe: ProbeResult? = null
    private var attempt: GitAttempt? = null
    private var stopCommand: ((AppStopReason) -> Unit)? = null
    private var watch: Job? = null
    private var reopen = false
    private var ended = false
    private var lostSeen: Set<ULong>? = null

    // The turn of the page's open until the first view's command opens, whether the first view
    // runs yet, and whether the user cancelled the open.
    private var opening: Long? = null
    private var firstView = false
    private var openCancelled = false

    /** Starts the page: the probe, the path, then the first view. */
    fun start() = launch { opening -> openPage(opening) }

    /** Starts the page again from the probe: Try again or Reconnect of the whole page. */
    fun restart() {
        shown.update { GitPageState(noNetwork = it.noNetwork) }
        start()
    }

    /** Selects [view] and runs it. */
    fun select(view: GitView) {
        val state = shown.value
        if (state.stage !is GitStage.Ready || state.off.containsKey(view)) return
        shown.update { it.copy(selected = view) }
        runSelected(rerun = false)
    }

    /** Runs the selected view again; the view stays while it runs. */
    fun runAgain() {
        if (!shown.value.canRunAgain) return
        runSelected(rerun = true)
    }

    /** Try again or Reconnect of what failed: the page, or the selected view. */
    fun retry() {
        if (shown.value.stage !is GitStage.Ready) restart() else runSelected(rerun = false)
    }

    /** Cancels what runs: the open in line, or the command. While the page opens, also what starts next. */
    fun cancel() {
        val (open, stop) =
            synchronized(this) {
                if (opening == turn) openCancelled = true
                attempt to stopCommand
            }
        if (stop != null) stop(AppStopReason.UserCancel) else open?.cancel()
    }

    /** Cancels the attempt the page waits behind, when it is still [ahead]. */
    fun cancelAhead(ahead: AttemptInfo) {
        synchronized(this) { attempt }?.cancelAhead(ahead)
    }

    /** Opens the diff page of [target]; a run again of the view under it stops. */
    fun openDiff(target: DiffTarget) {
        shown.update { it.copy(diff = DiffPage(target, DiffContent.Running()), rerunning = false) }
        runDiff(target)
    }

    /** Runs the diff page's command again: Try again or Reconnect on it. */
    fun retryDiff() {
        shown.value.diff?.let { openDiff(it.target) }
    }

    /**
     * The SFTP path at which Explorer opens the worktree row [index] of the view shown: only while
     * the shared conditions hold and the check found a folder at its path; null otherwise.
     */
    fun explorerPath(index: Int): String? {
        val shownList = shown.value.content as? ViewContent.Worktrees ?: return null
        val validity = (shownList.way as? WorktreeWay.On)?.validity?.getOrNull(index)
        if (validity != WorktreeValidity.Folder) return null
        val entry = shownList.worktrees.entries.getOrNull(index) ?: return null
        val scheme = (synchronized(this) { probe }?.finding?.path as? Probed.Known)?.value
        return sftpPathOf(entry.path, scheme, entry.pathIsUtf8)
    }

    /** Leaves the diff page; what it runs stops. */
    fun closeDiff() {
        if (shown.value.diff?.content is DiffContent.Running) cancel()
        synchronized(this) { turn++ }
        shown.update { it.copy(diff = null) }
    }

    /**
     * The command a diagnosis of this page is to read, as it would be sent: the selected view's,
     * the path check's while no view is selected, and the probe's before the probe has settled.
     */
    @WorkerThread
    fun diagnosisCommand(): String? {
        val state = shown.value
        val repo = gitPath()
        return line.git.diagnosisCommand(profileId) { commands -> commandOf(commands, state.selected, repo) }
    }

    private fun commandOf(
        commands: GitCommands,
        view: GitView?,
        repo: String,
    ) = when (view) {
        GitView.Status -> commands.status(repo)
        GitView.Log -> commands.log(repo)
        GitView.Worktrees -> commands.worktrees(repo)
        GitView.Diff, null -> commands.repository(repo)
    }

    // The path as Git takes it: from the home where commands run, `~` read as that home.
    private fun gitPath(): String {
        val scheme = (synchronized(this) { probe }?.finding?.path as? Probed.Known)?.value
        return typedGitPath(gitPathOf(path, scheme))
    }

    private fun launch(block: (Long) -> Unit) {
        val mine =
            synchronized(this) {
                if (ended) return
                stopRunningLocked()
                ++turn
            }
        scope.launch {
            try {
                block(mine)
            } catch (e: IllegalStateException) {
                // What the page released may refuse a call still on its way; only a live page's failure counts.
                if (synchronized(this@GitPageModel) { !ended }) throw e
            }
        }
    }

    private fun stopRunningLocked() {
        val stop = stopCommand
        val open = attempt
        stopCommand = null
        attempt = null
        watch?.cancel()
        watch = null
        // A run that is replaced is stopped as the user's; its result is dropped by its turn.
        if (stop != null) stop(AppStopReason.UserCancel) else open?.cancel()
    }

    private fun current(mine: Long) = synchronized(this) { turn == mine && !ended }

    private fun openPage(mine: Long) {
        synchronized(this) {
            opening = mine
            firstView = false
            openCancelled = false
        }
        shown.update { it.copy(stage = GitStage.Opening()) }
        val result =
            when (val outcome = line.git.probe(this, profileId)) {
                ProbeOutcome.Late -> return
                is ProbeOutcome.Failed -> return failPage(mine, GitFailure(outcome.fault, kind = CommandKind.Probe))
                is ProbeOutcome.Ready -> outcome.result
            }
        if (!current(mine)) return
        synchronized(this) { probe = result }
        val shell = (result.finding.shell as? Probed.Known)?.value
        val set = result.shellSetting != ProfileShell.AUTO
        val head = shell?.let { GitHead(it, set, result.finding.version?.toString()) }
        shown.update { it.copy(head = head) }
        val views = GitUse.views(result, result.connection)
        if (views is Availability.Unavailable) return failPage(mine, GitFailure(GitFault.Unavailable(views.reason)))
        // The path check opens its own command: until it opens, the page shows the open and its line.
        val repo =
            when (val outcome = line.git.repository(this, profileId, gitPath())) {
                GitOutcome.Late -> return
                is GitOutcome.Failed -> return failPage(mine, failedRun(outcome, CommandKind.Repository))
                is GitOutcome.Ok -> outcome
            }
        if (!current(mine)) return
        // A cancel after the path check's command ended: the first view does not start.
        if (openCut(mine)) {
            closing.value = true
            return
        }
        val state = repo.value
        if (state is RepoState.Refused) {
            return failPage(mine, GitFailure(GitFault.Repository(state.reason), repo.run, CommandKind.Repository))
        }
        val off = mutableMapOf<GitView, ViewOff>()
        if (!state.allows(GitView.Status)) off[GitView.Status] = ViewOff.NoWorkTree
        shell?.let { kind ->
            for (view in RemoteShell.unsupportedViews(kind)) off.putIfAbsent(view, ViewOff.ShellCannotCarry)
        }
        // The page opens on Status, or on Log when Status is off.
        val first = SWITCH_VIEWS.firstOrNull { it !in off }
        shown.update { it.copy(stage = GitStage.Ready(state), off = off, selected = first) }
        if (first == null) return
        synchronized(this) { firstView = true }
        runView(mine, first, rerun = false)
    }

    private fun failPage(
        mine: Long,
        failure: GitFailure,
    ) {
        if (!current(mine)) return
        if (closesThePage(failure.fault) || openCut(mine)) {
            closing.value = true
            return
        }
        noteReopen(failure.fault)
        // The network's state stays as the notices left it: one back before the failure came still is.
        shown.update { it.copy(stage = GitStage.Failed(failure)) }
    }

    // A cancel before the first view closes the page and returns to where it was opened from.
    private fun closesThePage(fault: GitFault): Boolean {
        val stage = shown.value.stage
        val beforeReady = stage is GitStage.Opening || stage is GitStage.Detecting
        return beforeReady && cancelled(fault)
    }

    // The user cancelled this open before the first view's command opened: the page closes.
    private fun openCut(mine: Long) = synchronized(this) { opening == mine && openCancelled }

    private fun cancelled(fault: GitFault) =
        (fault as? GitFault.Stopped)?.reason == StopReason.UserCancel ||
            (fault as? GitFault.AppStopped)?.reason == AppStopReason.UserCancel

    private fun runSelected(rerun: Boolean) {
        val view = shown.value.selected ?: return
        launch { mine -> runView(mine, view, rerun) }
    }

    private fun runView(
        mine: Long,
        view: GitView,
        rerun: Boolean,
    ) {
        shown.update {
            if (rerun) it.copy(rerunning = true) else it.copy(content = ViewContent.Running(), rerunning = false)
        }
        val repo = gitPath()
        val content: ViewContent =
            when (view) {
                GitView.Status -> {
                    when (val r = line.git.status(this, profileId, repo)) {
                        GitOutcome.Late -> return
                        is GitOutcome.Failed -> failedView(r, CommandKind.Status)
                        is GitOutcome.Ok -> ViewContent.Status(r.value)
                    }
                }

                GitView.Log -> {
                    when (val r = line.git.log(this, profileId, repo)) {
                        GitOutcome.Late -> return
                        is GitOutcome.Failed -> failedView(r, CommandKind.Log)
                        is GitOutcome.Ok -> ViewContent.Log(r.value)
                    }
                }

                GitView.Worktrees -> {
                    when (val r = line.git.worktrees(this, profileId, repo)) {
                        GitOutcome.Late -> {
                            return
                        }

                        is GitOutcome.Failed -> {
                            if (r.fault == GitFault.WorktreesUnsupported) return worktreesOff(mine)
                            failedView(r, CommandKind.Worktrees)
                        }

                        is GitOutcome.Ok -> {
                            ViewContent.Worktrees(r.value, WorktreeWay.NotChecked)
                        }
                    }
                }

                GitView.Diff -> {
                    return
                }
            }
        if (!current(mine)) return
        if (openCut(mine)) {
            closing.value = true
            return
        }
        synchronized(this) { if (opening == mine) opening = null }
        val failed = content as? ViewContent.Failed
        // A result tells a network is there; a failure leaves the network's state as the notices
        // left it, a network back before the failure came included.
        shown.update {
            it.copy(
                content = content,
                rerunning = false,
                noNetwork = it.noNetwork && failed != null,
                networkBack = it.networkBack && failed != null,
                maybeLost = false,
            )
        }
        failed?.let { noteReopen(it.failure.fault) }
        if (content is ViewContent.Worktrees) checkWay(mine, content.worktrees)
    }

    private fun failedView(
        failed: GitOutcome.Failed,
        kind: CommandKind,
    ) = ViewContent.Failed(failedRun(failed, kind))

    private fun failedRun(
        failed: GitOutcome.Failed,
        kind: CommandKind,
    ) = GitFailure(failed.fault, failed.run, kind)

    // This Git cannot list worktrees: the view goes off with its reason, and the page shows the first view left.
    private fun worktreesOff(mine: Long) {
        if (!current(mine)) return
        val off = shown.value.off + (GitView.Worktrees to ViewOff.WorktreesUnsupported)
        val first = SWITCH_VIEWS.firstOrNull { it !in off }
        shown.update { it.copy(off = off, selected = first, rerunning = false) }
        if (first != null) runView(mine, first, rerun = false)
    }

    // Whether a worktree may open Explorer, checked after the list is read: the path style and the
    // SFTP destination first, then each row's folder.
    private fun checkWay(
        mine: Long,
        worktrees: GitWorktrees,
    ) {
        val found = synchronized(this) { probe } ?: return
        val sftp = line.sftpValue(this, profileId)
        val way = GitUse.crossing(found, found.connection, sftp)
        if (way is Availability.Unavailable) return setWay(mine, WorktreeWay.Off(way.reason))
        setWay(mine, WorktreeWay.On(null))
        val scheme = (found.finding.path as? Probed.Known)?.value
        setWay(mine, WorktreeWay.On(line.checkWorktrees(this, profileId, worktrees.entries, scheme)))
    }

    private fun setWay(
        mine: Long,
        way: WorktreeWay,
    ) {
        if (!current(mine)) return
        shown.update { s ->
            val shownList = s.content as? ViewContent.Worktrees ?: return@update s
            s.copy(content = shownList.copy(way = way))
        }
    }

    private fun runDiff(target: DiffTarget) {
        launch { mine ->
            val stage = shown.value.stage
            val outcome =
                when (target) {
                    is DiffTarget.File -> {
                        val worktree = (stage as? GitStage.Ready)?.repo as? RepoState.WorkTree ?: return@launch
                        val status = (shown.value.content as? ViewContent.Status)?.status
                        val hasHead = status?.branch?.oid != null
                        line.git.uncommittedDiff(this, profileId, worktree, target.entry, hasHead)
                    }

                    is DiffTarget.Commit -> {
                        line.git.commitDiff(this, profileId, gitPath(), target.entry.oid)
                    }
                }
            val content =
                when (outcome) {
                    GitOutcome.Late -> return@launch
                    is GitOutcome.Failed -> DiffContent.Failed(GitFailure(outcome.fault, outcome.run, CommandKind.Diff))
                    is GitOutcome.Ok -> DiffContent.Loaded(outcome.value)
                }
            if (!current(mine)) return@launch
            val failed = content as? DiffContent.Failed
            shown.update { s ->
                if (s.diff?.target != target) return@update s
                val kept = failed != null
                s.copy(
                    diff = DiffPage(target, content),
                    noNetwork = s.noNetwork && kept,
                    networkBack = s.networkBack && kept,
                )
            }
            failed?.let { noteReopen(it.failure.fault) }
        }
    }

    // A command the app closed in the background runs again once the app comes back.
    private fun noteReopen(fault: GitFault) {
        val background =
            fault == GitFault.Closed(CloseReason.Background) || fault == GitFault.Stopped(StopReason.Background)
        if (!background) return
        synchronized(this) { reopen = true }
        if (line.foreground()) reopenOn(ReopenReason.Foreground)
    }

    override fun started(attempt: GitAttempt) {
        val follow =
            scope.launch {
                attempt.status.collect { status -> showPending(status) }
            }
        val cut =
            synchronized(this) {
                this.attempt = attempt
                stopCommand = null
                watch?.cancel()
                watch = follow
                opening == turn && openCancelled
            }
        // The open was cancelled before this attempt began: it stops as it starts.
        if (cut) attempt.cancel()
    }

    override fun opened(stop: (AppStopReason) -> Unit) {
        val cut =
            synchronized(this) {
                val cut = opening == turn && openCancelled
                // The first view's command opened: a cancel from now on is the view's.
                if (!cut && firstView && opening == turn) opening = null
                stopCommand = stop
                watch?.cancel()
                watch = null
                cut
            }
        // The open was cancelled before this command opened: it stops at once.
        if (cut) return stop(AppStopReason.UserCancel)
        showPending(AttemptStatus.Running)
        shown.update { s -> if (s.stage is GitStage.Opening) s.copy(stage = GitStage.Detecting) else s }
    }

    private fun showPending(status: AttemptStatus) {
        val pending =
            when (status) {
                is AttemptStatus.Waiting -> Pending(status.ahead, queued = true)
                is AttemptStatus.Held, is AttemptStatus.Running -> Pending()
                is AttemptStatus.Done -> return
            }
        shown.update { s ->
            val diff = s.diff
            if (diff != null && diff.content is DiffContent.Running) {
                s.copy(diff = diff.copy(content = DiffContent.Running(pending)))
            } else if (s.stage is GitStage.Opening || (s.stage is GitStage.Detecting && pending.queued)) {
                // Before the first view, an open in line is shown with its Cancel, detection or not.
                s.copy(stage = GitStage.Opening(pending))
            } else if (s.content is ViewContent.Running) {
                s.copy(content = ViewContent.Running(pending))
            } else {
                s
            }
        }
    }

    override fun onNotice(notice: SshNotice) {
        when (notice) {
            is SshNotice.NetworkMissing -> {
                // The connections wait a while for a network before they stop the command.
                shown.update { it.copy(noNetwork = true, networkBack = false) }
            }

            is SshNotice.CanReopen -> {
                reopenOn(notice.reason)
            }

            is SshNotice.Closed -> {
                // The command's own end says it was closed; the page shows that.
            }
        }
    }

    private fun reopenOn(reason: ReopenReason) {
        when (reason) {
            // The page's command runs again: the diff's when the diff page is open, else the view's.
            ReopenReason.Foreground -> {
                val again = synchronized(this) { reopen.also { reopen = false } }
                if (!again) return
                if (shown.value.diff != null) retryDiff() else retry()
            }

            ReopenReason.NetworkAppeared, ReopenReason.NetworkReturned -> {
                // A network came back in time: the command goes on, with no band. One closed for
                // want of a network now offers Reconnect with a network there.
                shown.update { it.copy(noNetwork = false, networkBack = true) }
            }

            ReopenReason.NetworkSettled -> {
                // A changed network already offers Reconnect; a network is there.
                shown.update { it.copy(noNetwork = false) }
            }
        }
    }

    /**
     * Notes the SSH sessions of the process that were lost: [lost] all of them, [ours] those of
     * this page's host. One of the host's that was not lost before, while a view's result is shown
     * and no command runs, puts the hint that this page's connection may be lost too; the next
     * result clears it. The first call only takes note.
     */
    fun noteLostSessions(
        lost: Set<ULong>,
        ours: Set<ULong>,
    ) {
        val fresh =
            synchronized(this) {
                val before = lostSeen
                lostSeen = lost
                before != null && ours.any { it !in before }
            }
        if (!fresh) return
        shown.update { s ->
            val content = s.content
            val result = content is ViewContent.Status || content is ViewContent.Log || content is ViewContent.Worktrees
            val idle = !s.rerunning && s.diff?.content !is DiffContent.Running
            if (s.stage is GitStage.Ready && result && idle) s.copy(maybeLost = true) else s
        }
    }

    /** Ends the page: what runs stops, and nothing starts again. Call it off the main thread. */
    @WorkerThread
    fun end() {
        synchronized(this) {
            ended = true
            reopen = false
            stopRunningLocked()
        }
        line.release(this)
        scope.cancel()
    }
}

/**
 * A path the user typed, as Git takes it: commands run in the remote home, so `~` is that home
 * (`.`) and `~/x` is `x` below it. Any other path is given as it is.
 */
fun typedGitPath(path: String): String {
    if (path == "~") return "."
    if (!path.startsWith("~/")) return path
    return path.removePrefix("~/").ifEmpty { "." }
}

/** What the app remembers of each profile's probe, for every screen of the process that reads Git. */
internal val appProbes = ProbeMemory()

/**
 * The Git page's line through [connections], with the shells of [profiles] and the configuration
 * of [folder]. Each command's open is told to an owner that watches it ([GitAttemptWatch]), so the
 * page shows the line and can stop it. [memory] keeps the probes; the app's is one for the process.
 */
class AppGitLine(
    private val connections: SshConnections,
    profiles: SshProfiles,
    private val folder: SshFolder,
    memory: ProbeMemory = appProbes,
) : GitLine {
    /** The line of the app's connections. */
    constructor(net: AppNet) : this(net.connections, net.profiles, net.sshFolder)

    override val git = RemoteGit(watched(GitBackend.of(connections, profiles, folder, ::preparing)), memory)

    // A reading's registration waits its turn as an open does: the owner shows it and can cancel it.
    private fun preparing(
        owner: SshOwner,
        prepare: SshConnections.Attempt<Registered>,
    ) {
        (owner as? GitAttemptWatch)?.started(watchOf(prepare))
    }

    private fun watchOf(open: SshConnections.Attempt<*>) =
        object : GitAttempt {
            override val status = open.status

            override fun cancel() = open.cancel()

            override fun cancelAhead(ahead: AttemptInfo) = open.cancelAhead(ahead)
        }

    private fun watched(base: GitBackend): GitBackend =
        object : GitBackend by base {
            override fun exec(
                owner: SshOwner,
                profileId: String,
                command: String,
                limit: Duration,
            ): OpenResult<ExecSource> {
                val open = connections.openExec(owner, profileId, command, limit)
                val watch = owner as? GitAttemptWatch
                watch?.started(watchOf(open))
                return when (val opened = open.await()) {
                    is OpenResult.Opened -> {
                        val source = ExecSource.of(opened.value)
                        watch?.opened(source::stop)
                        OpenResult.Opened(source)
                    }

                    is OpenResult.Failed -> {
                        opened
                    }

                    is OpenResult.Stopped -> {
                        opened
                    }
                }
            }
        }

    override fun sftpValue(
        owner: GitPageModel,
        profileId: String,
    ): ConnectionValue? = sftpConnectionValue(connections, folder, owner, profileId)

    override fun checkWorktrees(
        owner: GitPageModel,
        profileId: String,
        entries: List<WorktreeEntry>,
        scheme: PathScheme?,
    ) = WorktreeCheck.checkOpening(connections, owner, profileId, entries, scheme)

    override fun release(owner: GitPageModel) = connections.release(owner)

    override fun foreground() = connections.inForeground
}

/**
 * The connection value of [profileId]'s SFTP session for [owner], as the configuration of [folder]
 * reads now through [connections]; null when the reading cannot stand for one.
 */
@WorkerThread
internal fun sftpConnectionValue(
    connections: SshConnections,
    folder: SshFolder,
    owner: SshOwner,
    profileId: String,
): ConnectionValue? =
    try {
        val generation = folder.readConfig().generation
        val read = SshDiagnosis.of(connections).run(owner, profileId, SshPurposeInput.Sftp)
        (read as? SshDiagnosis.Result.ForTarget)?.record?.let { ConnectionValue.of(it, generation) }
    } catch (_: SshFileException) {
        null
    }
