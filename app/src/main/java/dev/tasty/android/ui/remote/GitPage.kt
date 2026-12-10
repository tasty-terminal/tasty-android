package dev.tasty.android.ui.remote

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.tasty.android.AppNet
import dev.tasty.android.MainActivity
import dev.tasty.android.net.HostEndpoints
import dev.tasty.android.remote.git.DiffData
import dev.tasty.android.remote.git.DiffLineKind
import dev.tasty.android.remote.git.GitLog
import dev.tasty.android.remote.git.GitStatus
import dev.tasty.android.remote.git.GitView
import dev.tasty.android.remote.git.GitWorktrees
import dev.tasty.android.remote.git.LogEntry
import dev.tasty.android.remote.git.ShellKind
import dev.tasty.android.remote.git.StatusEntry
import dev.tasty.android.remote.git.StatusRecord
import dev.tasty.android.remote.git.UnavailableReason
import dev.tasty.android.remote.git.WorktreeEntry
import dev.tasty.android.remote.git.WorktreeValidity
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.parts.DiffLineRow
import dev.tasty.android.ui.parts.DiffRow
import dev.tasty.android.ui.parts.DiffRowKind
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.LineKind
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.Mark
import dev.tasty.android.ui.parts.MarkTone
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.ProgressBlock
import dev.tasty.android.ui.parts.Reason
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.RowValue
import dev.tasty.android.ui.parts.SwitchView
import dev.tasty.android.ui.parts.TitleAction
import dev.tasty.android.ui.parts.ViewSwitch
import dev.tasty.android.ui.parts.bottomRule
import dev.tasty.android.ui.parts.diffDigits
import dev.tasty.android.ui.parts.lineStyle
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.tasty_net.SshSessionCauseKind
import uniffi.tasty_net.SshSessionRecord
import uniffi.tasty_net.SshSessionStateKind
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import dev.tasty.android.ui.TastyTokens as T

/** The remote Git destination: one host's Git at a path the user gives, read only. */
object GitDestination : RemoteDestination {
    override val id = "git"
    override val label = R.string.host_open_git
    override val icon = TastyIcons.gitBranch
    override val detail = R.string.host_open_git_sub
    override val needsPath = true
    override val pathPrompt = PathPrompt(R.string.git_path_title, R.string.git_path_hint, R.string.git_path_open)

    @Composable
    override fun Page(
        profileId: String,
        path: String?,
        navigator: RemoteNavigator,
        keep: PageKeep,
    ) {
        // The settings check takes the command the page would send.
        GitPage(profileId, path.orEmpty(), navigator, keep = keep) { command -> navigator.inspect(profileId, command) }
    }
}

/** The Git pages' models, kept across a recreation of the activity. */
class GitPages : ViewModel() {
    private val models = HashMap<String, GitPageModel>()

    /** The model of the page [key], made and started with [make] the first time. */
    fun model(
        key: String,
        make: () -> GitPageModel,
    ): GitPageModel = synchronized(models) { models.getOrPut(key) { make().also(GitPageModel::start) } }

    /** Ends and forgets the model of the page [key]. */
    fun drop(key: String) {
        synchronized(models) { models.remove(key) }?.let { model -> Thread { model.end() }.start() }
    }

    override fun onCleared() {
        val all = synchronized(models) { models.values.toList().also { models.clear() } }
        Thread { all.forEach(GitPageModel::end) }.start()
    }
}

/**
 * The Git page of [profileId] at [path]: the head (the shell and the Git version), the view switch
 * and the selected view, or what takes the page's place. A status row opens that file's
 * uncommitted diff and a log row that commit's diff, on a page of their own. [onDiagnose], when
 * given, opens the SSH settings check with the command the page would send. With [keep], a page
 * another destination covers keeps its model, with the view and what it read, until it leaves the
 * stack.
 */
@Composable
fun GitPage(
    profileId: String,
    path: String,
    navigator: RemoteNavigator,
    keep: PageKeep? = null,
    onDiagnose: ((command: String?) -> Unit)? = null,
) {
    val context = LocalContext.current
    val net = remember(context) { AppNet.of(context) }
    val activity = LocalActivity.current as? MainActivity
    val pages: GitPages = viewModel()
    val key = rememberSaveable { UUID.randomUUID().toString() }
    val model = remember(key) { pages.model(key) { GitPageModel(profileId, path, AppGitLine(net)) } }
    // The kept pages of the remote screens: a page a destination covers is released when it leaves the stack.
    val keptPages = viewModel<HostPages>().kept
    DisposableEffect(model) {
        onDispose {
            if (activity?.isChangingConfigurations == true) return@onDispose
            if (keep?.held() == true) keptPages.keep(keep.slot, key, pages::drop) else pages.drop(key)
        }
    }
    val alias by produceState(profileId, profileId) {
        value = withContext(Dispatchers.IO) { net.profiles.get(profileId)?.alias } ?: profileId
    }
    val closed by model.closed.collectAsState()
    LaunchedEffect(closed) { if (closed) navigator.back() }
    LostSessions(net, profileId, model)
    val state by model.state.collectAsState()
    val place =
        remember(alias) {
            FeedbackPlace(alias, net.sftpRequestTimeout.seconds) {
                activity?.localNetwork?.action() ?: FeedbackAction.TryAgain
            }
        }
    val onAction: (FeedbackAction) -> Unit = { action ->
        when (action) {
            FeedbackAction.TryAgain, FeedbackAction.Reconnect -> {
                if (state.diff != null) model.retryDiff() else model.retry()
            }

            FeedbackAction.Cancel -> {
                model.cancel()
            }

            FeedbackAction.CancelOther -> {
                pendingOf(state)?.ahead?.let(model::cancelAhead)
            }

            FeedbackAction.RequestPermission -> {
                activity?.localNetwork?.request()
            }

            FeedbackAction.OpenSettings -> {
                activity?.localNetwork?.openSettings()
            }

            // The shell is set on the host page, which is the page before.
            FeedbackAction.SetShell -> {
                navigator.back()
            }

            // The host is gone: its page is passed by.
            FeedbackAction.GoToRemote -> {
                navigator.toHosts()
            }

            FeedbackAction.EditConfig,
            FeedbackAction.Reload,
            FeedbackAction.RemoveFromHosts,
            FeedbackAction.FinishDelete,
            -> {
                Unit
            }
        }
    }
    val scope = rememberCoroutineScope()
    // The command is built off the main thread: it reads the profile's shell.
    val diagnose =
        onDiagnose?.let { open ->
            {
                scope.launch {
                    val command = withContext(Dispatchers.IO) { model.diagnosisCommand() }
                    open(command)
                }
                Unit
            }
        }
    val diff = state.diff
    if (diff != null) {
        GitDiffPage(diff, state, place, model::closeDiff, onAction)
    } else {
        // A worktree row opens Explorer at its path over this page.
        val openExplorer = { index: Int ->
            model.explorerPath(index)?.let { folder -> navigator.open(ExplorerDestination.id, profileId, folder) }
            Unit
        }
        GitViews(alias, path, state, place, model, navigator::back, onAction, diagnose, openExplorer)
    }
}

/**
 * Tells [model] of the lost SSH sessions: all of them, and those of [profileId] by the Remote
 * page's rule ([HostEndpoints.owner]), once the profiles are read.
 */
@Composable
private fun LostSessions(
    net: AppNet,
    profileId: String,
    model: GitPageModel,
) {
    val noRecords = remember { MutableStateFlow(emptyList<SshSessionRecord>()) }
    val records by (net.events?.sessions ?: noRecords).collectAsState()
    val endpoints by net.endpoints.all.collectAsState()
    val profiles by produceState<Set<String>?>(null) {
        val read = withContext(Dispatchers.IO) { net.profiles.list() }
        value = read.map { it.id }.toSet()
    }
    LaunchedEffect(records, endpoints, profiles) {
        val ids = profiles ?: return@LaunchedEffect
        val lost =
            records.filter { it.state == SshSessionStateKind.CLOSED && it.cause?.kind is SshSessionCauseKind.Lost }
        val ours = lost.filter { HostEndpoints.owner(it, endpoints, ids) == profileId }
        model.noteLostSessions(lost.map { it.id }.toSet(), ours.map { it.id }.toSet())
    }
}

// What the page waits on, to cancel the attempt ahead.
private fun pendingOf(state: GitPageState): Pending? =
    (state.diff?.content as? DiffContent.Running)?.pending
        ?: (state.stage as? GitStage.Opening)?.pending
        ?: (state.content as? ViewContent.Running)?.pending

@Composable
private fun GitViews(
    alias: String,
    path: String,
    state: GitPageState,
    place: FeedbackPlace,
    model: GitPageModel,
    onBack: () -> Unit,
    onAction: (FeedbackAction) -> Unit,
    onDiagnose: (() -> Unit)?,
    onOpenExplorer: (Int) -> Unit,
) {
    val actions =
        listOf(
            TitleAction(TastyIcons.refresh, stringResource(R.string.git_reload), state.canRunAgain, model::runAgain),
            TitleAction(TastyIcons.settings, stringResource(R.string.git_check_command), onDiagnose != null) {
                onDiagnose?.invoke()
            },
        )
    PageFrame(alias, onBack, sub = path, subIsPath = true, actions = actions, busy = state.rerunning) {
        state.head?.let { HeadRow(it) }
        when (val stage = state.stage) {
            is GitStage.Opening -> {
                OpeningBlock(stage.pending, alias, onAction)
            }

            GitStage.Detecting -> {
                ProgressBlock(stringResource(R.string.git_detecting))
            }

            is GitStage.Failed -> {
                FaultReplace(stage.failure, state, place, onAction)
            }

            is GitStage.Ready -> {
                ReadyViews(state, place, model, onAction, onOpenExplorer)
            }
        }
    }
}

/** The shell in effect and how it was settled, and the Git version at the end. */
@Composable
private fun HeadRow(head: GitHead) {
    val version = head.version
    ListRow(
        name = shellName(head.shell),
        icon = TastyIcons.terminal,
        nameKind = LineKind.Mono,
        detail = stringResource(if (head.set) R.string.host_shell_set_sub else R.string.git_shell_detected),
        end = if (version != null) ({ RowValue(stringResource(R.string.git_version, version), mono = true) }) else null,
    )
}

// The shell the page's head shows, once the probe found it.
private fun headShell(state: GitPageState): String? = state.head?.let { shellName(it.shell) }

/** The shell as SSH settings write it; it is a value, not translated. */
fun shellName(shell: ShellKind): String =
    when (shell) {
        ShellKind.Posix -> "posix"
        ShellKind.PowerShell -> "powershell"
        ShellKind.Cmd -> "cmd"
    }

@Composable
private fun OpeningBlock(
    pending: Pending,
    alias: String,
    onAction: (FeedbackAction) -> Unit,
) {
    val cancel = stringResource(R.string.btn_cancel)
    if (!pending.queued) {
        ProgressBlock(stringResource(R.string.conn_opening, alias)) {
            FrameButton(cancel, { onAction(FeedbackAction.Cancel) }, block = true)
        }
        return
    }
    val ahead = pending.ahead
    val kind = ahead?.let(::ownerKind)
    val body = kind?.let { stringResource(R.string.conn_queued_body, stringResource(it.label), alias) }
    ProgressBlock(stringResource(R.string.conn_queued_title), body = body) {
        FrameButton(cancel, { onAction(FeedbackAction.Cancel) }, block = true)
        if (ahead != null) {
            CancelOther(onAction)
        }
    }
}

@Composable
private fun FaultReplace(
    failure: GitFailure,
    state: GitPageState,
    place: FeedbackPlace,
    onAction: (FeedbackAction) -> Unit,
) {
    val at =
        GitPlace(
            place,
            headShell(state),
            state.head?.version,
            failure.kind?.timeLimit?.seconds ?: 0,
            failure.run?.let { String(it.stderr, Charsets.UTF_8) },
            state.networkBack,
            failure.run?.appStop,
        )
    val feedback = gitFeedback(failure.fault, at) ?: return
    FeedbackReplace(feedback, onAction, enabled = { it != FeedbackAction.Reconnect || state.reconnectOn })
}

@Composable
private fun ColumnScope.ReadyViews(
    state: GitPageState,
    place: FeedbackPlace,
    model: GitPageModel,
    onAction: (FeedbackAction) -> Unit,
    onOpenExplorer: (Int) -> Unit,
) {
    val labels = SWITCH_VIEWS.associateWith { stringResource(viewLabel(it)) }
    val views = SWITCH_VIEWS.map { SwitchView(it, labels.getValue(it), enabled = it !in state.off) }
    val shell = headShell(state).orEmpty()
    val reasons =
        state.off.map { (view, off) ->
            when (off) {
                ViewOff.NoWorkTree -> stringResource(R.string.git_off_status_bare)
                ViewOff.WorktreesUnsupported -> stringResource(R.string.git_off_worktrees_old)
                ViewOff.ShellCannotCarry -> stringResource(R.string.git_off_view_shell, labels.getValue(view), shell)
            }
        }
    ViewSwitch(views, state.selected, model::select, reasons = reasons)
    ConnectionBand(state)
    when (val content = state.content) {
        null -> {
            Unit
        }

        is ViewContent.Running -> {
            RunningBlock(content.pending, onAction)
        }

        is ViewContent.Failed -> {
            FaultReplace(content.failure, state, place, onAction)
        }

        is ViewContent.Status -> {
            StatusView(content.status, state.head?.version) { model.openDiff(DiffTarget.File(it)) }
        }

        is ViewContent.Log -> {
            LogView(content.log) { model.openDiff(DiffTarget.Commit(it)) }
        }

        is ViewContent.Worktrees -> {
            WorktreesView(content.worktrees, content.way, onOpenExplorer)
        }
    }
}

// The connection waits a while for a network; the view stays under this band.
private fun waitingFeedback() =
    Feedback(FeedbackTone.Warning, words(R.string.conn_no_network_title), words(R.string.conn_no_network_wait))

private fun viewLabel(view: GitView): Int =
    when (view) {
        GitView.Status -> R.string.git_view_status
        GitView.Log -> R.string.git_view_log
        GitView.Worktrees -> R.string.git_view_worktrees
        GitView.Diff -> R.string.git_diff_uncommitted
    }

@Composable
private fun CancelOther(onAction: (FeedbackAction) -> Unit) {
    FrameButton(stringResource(R.string.btn_cancel_other), { onAction(FeedbackAction.CancelOther) }, block = true)
}

@Composable
private fun RunningBlock(
    pending: Pending,
    onAction: (FeedbackAction) -> Unit,
) {
    val cancel = stringResource(R.string.btn_cancel)
    val title = if (pending.queued) R.string.conn_queued_title else R.string.git_running
    ProgressBlock(stringResource(title)) {
        FrameButton(cancel, { onAction(FeedbackAction.Cancel) }, block = true)
        if (pending.ahead != null) {
            CancelOther(onAction)
        }
    }
}

@Composable
private fun StatusView(
    status: GitStatus,
    version: String?,
    onOpen: (StatusEntry) -> Unit,
) {
    RowList {
        if (status.oldGitFsmonitorUnverified && version != null) {
            item(key = "old") { InfoBand(words(R.string.git_old_band, version)) }
        }
        if (status.truncated) item(key = "cut") { CutBand() }
        item(key = "branch") { BranchRow(status) }
        if (status.entries.isEmpty()) {
            item(key = "empty") { EmptyLine(R.string.git_status_empty) }
        }
        val keys = statusKeys(status.entries)
        items(status.entries.size, key = { keys[it] }) { index ->
            val entry = status.entries[index]
            StatusRow(entry, rule = index == 0) { onOpen(entry) }
        }
    }
}

/**
 * The list keys of status rows: each path with its old path, and a count after the first row
 * that has them, as two names that are not UTF-8 can read as the same text.
 */
fun statusKeys(entries: List<StatusEntry>): List<String> {
    val seen = HashMap<String, Int>()
    return entries.map { entry ->
        val key = "${entry.path}\u0000${entry.origPath}"
        val count = (seen[key] ?: 0) + 1
        seen[key] = count
        if (count == 1) key else "$key\u0000$count"
    }
}

@Composable
private fun InfoBand(text: Words) {
    FeedbackBand(Feedback(FeedbackTone.Info, body = text), {})
}

@Composable
private fun CutBand() {
    FeedbackBand(Feedback(FeedbackTone.Warning, body = words(R.string.git_cut_band)), {})
}

@Composable
private fun EmptyLine(text: Int) {
    Text(
        stringResource(text),
        Modifier.fillMaxWidth().padding(horizontal = T.androidPopupPaddingX, vertical = T.spaceSm),
        style = lineStyle(T.fontSizeBody, T.textMuted),
    )
}

@Composable
private fun BranchRow(status: GitStatus) {
    val branch = status.branch
    val head = branch.head
    val name = head ?: stringResource(R.string.git_detached, branch.oid?.take(7).orEmpty())
    val upstream = branch.upstream
    val detail =
        if (upstream != null) {
            stringResource(R.string.git_ahead_behind, upstream, branch.ahead ?: 0, branch.behind ?: 0)
        } else {
            stringResource(R.string.git_no_upstream)
        }
    val kind = if (head != null) LineKind.Mono else LineKind.Plain
    ListRow(name = name, icon = TastyIcons.gitBranch, nameKind = kind, detail = detail)
}

/** The mark of a status entry: its tone and words. */
private fun statusMark(entry: StatusEntry): Pair<MarkTone, Int> {
    val change = if (entry.index != '.') entry.index else entry.workTree
    return when (entry.record) {
        StatusRecord.Untracked, StatusRecord.Ignored -> MarkTone.Neutral to R.string.git_st_untracked
        StatusRecord.Unmerged -> MarkTone.Warning to R.string.git_st_conflict
        StatusRecord.Changed, StatusRecord.RenamedOrCopied -> changeMark(change)
    }
}

private fun changeMark(change: Char): Pair<MarkTone, Int> =
    when (change) {
        'A' -> MarkTone.Success to R.string.git_st_added
        'D' -> MarkTone.Danger to R.string.git_st_deleted
        'R' -> MarkTone.Neutral to R.string.git_st_renamed
        'C' -> MarkTone.Neutral to R.string.git_st_copied
        'T' -> MarkTone.Neutral to R.string.git_st_type
        else -> MarkTone.Neutral to R.string.git_st_modified
    }

/** Where an entry's change is: staged, not staged or both; none for an untracked or conflicted one. */
private fun stageWords(entry: StatusEntry): Int? {
    if (entry.record == StatusRecord.Untracked || entry.record == StatusRecord.Unmerged) return null
    val staged = entry.index != '.'
    val changed = entry.workTree != '.'
    return if (staged && changed) {
        R.string.git_st_both
    } else if (staged) {
        R.string.git_st_staged
    } else {
        R.string.git_st_unstaged
    }
}

@Composable
private fun StatusRow(
    entry: StatusEntry,
    rule: Boolean,
    onClick: () -> Unit,
) {
    val (tone, words) = statusMark(entry)
    val parts =
        listOfNotNull(
            stageWords(entry)?.let { stringResource(it) },
            entry.origPath?.let { stringResource(R.string.git_st_from, it) },
        )
    ListRow(
        name = entry.path,
        nameKind = LineKind.Path,
        detail = parts.joinToString(" · ").ifEmpty { null },
        end = { Mark(stringResource(words), tone = tone, glyph = tone == MarkTone.Warning) },
        chevron = true,
        rule = rule,
        onClick = onClick,
    )
}

@Composable
private fun LogView(
    log: GitLog,
    onOpen: (LogEntry) -> Unit,
) {
    RowList {
        if (log.truncated) item(key = "cut") { CutBand() }
        if (log.entries.isEmpty()) {
            item(key = "empty") { EmptyLine(R.string.git_log_empty) }
        }
        items(log.entries, key = { it.oid }) { entry -> LogRow(entry) { onOpen(entry) } }
    }
}

private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

/** A commit's time in the zone Git gave with it. */
fun commitTime(entry: LogEntry): String {
    val zone =
        runCatching {
            val z = entry.timeZone
            val sign = if (z[0] == '-') -1 else 1
            ZoneOffset.ofHoursMinutes(z.substring(0, 3).toInt(), sign * z.substring(3, 5).toInt())
        }.getOrDefault(ZoneOffset.UTC)
    return TIME.format(Instant.ofEpochSecond(entry.time).atOffset(zone))
}

/** A commit's second line: its short id, its author and its time. */
fun commitLine(entry: LogEntry): String = "${entry.oidShort} · ${entry.author} · ${commitTime(entry)}"

@Composable
private fun LogRow(
    entry: LogEntry,
    onClick: () -> Unit,
) {
    val first = entry.refs.firstOrNull()
    val more = entry.refs.size - 1
    val marks: (@Composable () -> Unit)? =
        first?.let {
            {
                Row(horizontalArrangement = Arrangement.spacedBy(T.spaceXs)) {
                    Mark(it)
                    if (more > 0) Mark(stringResource(R.string.git_refs_more, more))
                }
            }
        }
    ListRow(name = entry.summary, nameEnd = marks, detail = commitLine(entry), chevron = true, onClick = onClick)
}

@Composable
private fun WorktreesView(
    worktrees: GitWorktrees,
    way: WorktreeWay,
    onOpen: (Int) -> Unit,
) {
    val shared =
        when (way) {
            WorktreeWay.NotChecked -> R.string.cross_not_checked
            is WorktreeWay.Off -> crossReason(way.reason)
            is WorktreeWay.On -> if (way.validity == null) R.string.cross_not_checked else null
        }
    val validity = (way as? WorktreeWay.On)?.validity
    RowList {
        if (worktrees.lineBreaksAmbiguous) {
            item(key = "no-z") { InfoBand(words(R.string.git_wt_no_z_band)) }
        }
        if (worktrees.truncated) item(key = "cut") { CutBand() }
        item(key = "over") {
            Column(
                Modifier
                    .fillMaxWidth()
                    .bottomRule(T.menuSeparator)
                    .padding(horizontal = T.androidPopupPaddingX, vertical = T.spaceSm),
                verticalArrangement = Arrangement.spacedBy(T.spaceXs),
            ) {
                val count = worktrees.entries.size
                Text(
                    pluralStringResource(R.plurals.git_wt_count, count, count),
                    style = lineStyle(T.fontSizeCaption, T.textMuted),
                )
                shared?.let { Reason(stringResource(R.string.git_wt_explorer_off, stringResource(it))) }
            }
        }
        itemsIndexed(worktrees.entries) { index, entry ->
            WorktreeRow(entry, shared != null, validity?.getOrNull(index)) { onOpen(index) }
        }
    }
}

private fun LazyListScope.itemsIndexed(
    entries: List<WorktreeEntry>,
    row: @Composable (Int, WorktreeEntry) -> Unit,
) {
    items(entries.size, key = { "${entries[it].path}\u0000$it" }) { index -> row(index, entries[index]) }
}

private fun crossReason(reason: UnavailableReason): Int =
    when (reason) {
        UnavailableReason.PathSchemeUnknown -> R.string.cross_path_style_unknown

        UnavailableReason.SftpTargetDiffers, UnavailableReason.TargetDiffers -> R.string.cross_target_differs

        UnavailableReason.ShellUnknown,
        UnavailableReason.GitUnknown,
        UnavailableReason.GitMissing,
        UnavailableReason.VersionUnknown,
        UnavailableReason.GitTooOld,
        UnavailableReason.ShellCannotCarry,
        -> R.string.cross_not_checked
    }

/** A row's own reason: Not UTF-8 from what Git gave, else what the app's check found. */
private fun ownMark(
    entry: WorktreeEntry,
    sharedOff: Boolean,
    validity: WorktreeValidity?,
): Pair<MarkTone, Int>? {
    if (!entry.pathIsUtf8) return MarkTone.Warning to R.string.explorer_mark_not_utf8
    if (sharedOff) return null
    return when (validity) {
        null, WorktreeValidity.Folder -> null
        WorktreeValidity.Missing -> MarkTone.Warning to R.string.git_wt_missing
        WorktreeValidity.NotAFolder -> MarkTone.Warning to R.string.git_wt_not_folder
        WorktreeValidity.Denied -> MarkTone.Warning to R.string.git_wt_denied
        WorktreeValidity.NoSftpPath -> MarkTone.Warning to R.string.explorer_mark_not_utf8
        is WorktreeValidity.NotChecked -> MarkTone.Neutral to R.string.git_wt_unchecked
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorktreeRow(
    entry: WorktreeEntry,
    sharedOff: Boolean,
    validity: WorktreeValidity?,
    onOpen: () -> Unit,
) {
    val own = ownMark(entry, sharedOff, validity)
    val off = sharedOff || own != null || validity == null
    val where =
        if (entry.bare) {
            stringResource(R.string.git_wt_bare)
        } else if (entry.detached) {
            stringResource(R.string.git_detached, entry.oid)
        } else {
            entry.branch
        }
    val lock = entry.lockReason?.let { stringResource(R.string.git_wt_lock_reason, it) }
    val detail = listOfNotNull(where, lock).joinToString(" · ").ifEmpty { null }
    // Each mark: its tone, words and whether it has the tone's glyph. The lock's word says it all.
    val marks = mutableListOf<Triple<MarkTone, String, Boolean>>()
    if (entry.isMain) marks += Triple(MarkTone.Neutral, stringResource(R.string.git_wt_main), true)
    if (entry.locked) marks += Triple(MarkTone.Warning, stringResource(R.string.git_wt_locked), false)
    if (entry.prunable) marks += Triple(MarkTone.Neutral, stringResource(R.string.git_wt_prunable), true)
    own?.let { marks += Triple(it.first, stringResource(it.second), true) }
    ListRow(
        name = entry.path,
        icon = TastyIcons.folder,
        nameKind = LineKind.Path,
        nameEnd =
            marks.takeIf { it.isNotEmpty() }?.let { list ->
                {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(T.spaceXs)) {
                        for ((tone, text, glyph) in list) Mark(text, tone = tone, glyph = glyph)
                    }
                }
            },
        detail = detail,
        chevron = !off,
        enabled = !off,
        onClick = onOpen,
    )
}

/**
 * The band above the view or the open diff: waiting for a network, or the connection may be lost.
 * A failed read says it itself in its place.
 */
fun connectionBand(state: GitPageState): Feedback? {
    val diff = state.diff
    val failed = if (diff != null) diff.content is DiffContent.Failed else state.content is ViewContent.Failed
    return when {
        state.noNetwork && !failed -> waitingFeedback()
        state.maybeLost -> Feedback(FeedbackTone.Warning, body = words(R.string.conn_maybe_lost_band))
        else -> null
    }
}

@Composable
private fun ConnectionBand(state: GitPageState) {
    connectionBand(state)?.let { FeedbackBand(it, onAction = {}) }
}

/** The diff page, opened from a status row (one file, uncommitted) or a log row (one commit). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GitDiffPage(
    page: DiffPage,
    state: GitPageState,
    place: FeedbackPlace,
    onBack: () -> Unit,
    onAction: (FeedbackAction) -> Unit,
) {
    val (title, sub, isPath) =
        when (val target = page.target) {
            is DiffTarget.File -> Triple(target.entry.path.substringAfterLast('/'), target.entry.path, true)
            is DiffTarget.Commit -> Triple(target.entry.summary, commitLine(target.entry), false)
        }
    val head = (page.target as? DiffTarget.File)?.let { stringResource(R.string.git_diff_uncommitted) }
    PageFrame(title, onBack, sub = sub, subIsPath = isPath) {
        val refs = (page.target as? DiffTarget.Commit)?.entry?.refs.orEmpty()
        if (refs.isNotEmpty()) {
            FlowRow(
                Modifier
                    .fillMaxWidth()
                    .bottomRule(T.menuSeparator)
                    .padding(horizontal = T.androidPopupPaddingX, vertical = T.spaceSm),
                horizontalArrangement = Arrangement.spacedBy(T.spaceXs),
                verticalArrangement = Arrangement.spacedBy(T.spaceXs),
            ) {
                refs.forEach { Mark(it) }
            }
        }
        ConnectionBand(state)
        when (val content = page.content) {
            is DiffContent.Running -> RunningBlock(content.pending, onAction)
            is DiffContent.Failed -> FaultReplace(content.failure, state, place, onAction)
            is DiffContent.Loaded -> DiffFiles(content.diff.files, content.diff.truncated, head)
        }
    }
}

@Composable
private fun DiffFiles(
    files: List<DiffData>,
    truncated: Boolean,
    head: String?,
) {
    val rows = remember(files) { files.map(::diffRows) }
    val digits = remember(rows) { diffDigits(rows.flatten()) }
    RowList {
        if (truncated) item(key = "cut") { CutBand() }
        if (files.isEmpty()) item(key = "empty") { EmptyLine(R.string.git_diff_empty) }
        files.forEachIndexed { index, file ->
            item(key = "file$index") {
                ListRow(
                    name = file.filePath,
                    icon = TastyIcons.file,
                    nameKind = LineKind.Path,
                    detail = head,
                    rule = index > 0,
                )
            }
            items(rows[index].size, key = { "line$index:$it" }) { line -> DiffLineRow(rows[index][line], digits) }
        }
    }
}

/** A file's hunks as diff rows: each hunk's header, then its lines. */
fun diffRows(file: DiffData): List<DiffRow> =
    file.hunks.flatMap { hunk ->
        listOf(DiffRow(DiffRowKind.Hunk, hunk.header)) +
            hunk.lines.map { line ->
                val kind =
                    when (line.kind) {
                        DiffLineKind.Context -> DiffRowKind.Context
                        DiffLineKind.Addition -> DiffRowKind.Added
                        DiffLineKind.Deletion -> DiffRowKind.Removed
                    }
                DiffRow(kind, line.content, line.oldLineno, line.newLineno)
            }
    }
