package dev.tasty.android.ui.remote

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.tasty.android.AppNet
import dev.tasty.android.MainActivity
import dev.tasty.android.core.ProfileShell
import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.terminal.RemoteTerminal
import dev.tasty.android.ui.InputPopup
import dev.tasty.android.ui.ListPopup
import dev.tasty.android.ui.PopupFrame
import dev.tasty.android.ui.PopupItem
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.LineKind
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.Mark
import dev.tasty.android.ui.parts.MarkTone
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.ProgressBlock
import dev.tasty.android.ui.parts.ProgressRow
import dev.tasty.android.ui.parts.RowButton
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.RowValue
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.flow.MutableStateFlow
import uniffi.tasty_net.SshSessionRecord
import java.util.UUID
import dev.tasty.android.ui.TastyTokens as T

/**
 * The host page of the profile [profileId]: its problems, the connection check, the destinations
 * it opens ([RemoteDestinations]), its shell and keys, and its sessions; More renames or deletes
 * it. [onBack] goes back; [onOpen] opens a destination by its ID, with the path the user gave
 * when it needs one; [onEnded] goes back to the Remote page with the band of a delete (null for
 * none), or when the host is gone.
 *
 * The page's state ([HostPageModel]) lives across a recreation of the activity and ends when the
 * page leaves. The local network button of a failure is read again each time the page comes back,
 * such as from the system settings.
 */
@Composable
fun HostPage(
    profileId: String,
    onBack: () -> Unit,
    onTerminal: (RemoteTerminal) -> Unit,
    onOpen: (id: String, path: String?) -> Unit,
    onEnded: (Feedback?) -> Unit,
    onKeys: () -> Unit,
    onEditConfig: () -> Unit,
    onInspect: () -> Unit,
) {
    val context = LocalContext.current
    val net = remember(context) { AppNet.of(context) }
    val activity = LocalActivity.current
    val pages: HostPages = viewModel()
    val key = rememberSaveable { UUID.randomUUID().toString() }
    val model = remember(key) { pages.model(key) { HostPageModel(net, profileId) } }
    DisposableEffect(model) {
        onDispose {
            if (activity?.isChangingConfigurations == true) return@onDispose
            pages.drop(key)
        }
    }
    val ended by model.ended.collectAsState()
    LaunchedEffect(ended) { ended?.let { onEnded(it.band) } }

    val load by model.load.collectAsState()
    val check by model.check.state.collectAsState()
    if (check.gone || load is HostLoad.Gone) {
        HostGone(onBack) { onEnded(null) }
        return
    }
    when (val state = load) {
        is HostLoad.Loading, is HostLoad.Gone -> {
            PageFrame(stringResource(R.string.remote_title), onBack, busy = true) {
                ProgressBlock(stringResource(R.string.remote_loading))
            }
        }

        is HostLoad.Failed -> {
            PageFrame(stringResource(R.string.remote_title), onBack) {
                val kind = profileFileFeedback(state.failure)
                FeedbackReplace(kind.copy(title = words(R.string.remote_profiles_failed_title), body = kind.title), {})
            }
        }

        is HostLoad.Loaded -> {
            HostContent(
                state.host,
                model,
                net,
                activity as? MainActivity,
                onBack,
                onTerminal,
                onOpen,
                onKeys,
                onEditConfig,
                onInspect,
            )
        }
    }
}

/** The host was deleted: only that, with the way back to the Remote page. */
@Composable
private fun HostGone(
    onBack: () -> Unit,
    onRemote: () -> Unit,
) {
    PageFrame(stringResource(R.string.remote_title), onBack) {
        FeedbackReplace(profileGoneFeedback(), onAction = { onRemote() })
    }
}

/** The popups of the host page, kept across a recreation of the activity by their names. */
private object Popup {
    const val MORE = "more"
    const val SHELL = "shell"
    const val ADD_KEY = "add-key"
    const val RENAME = "rename"
    const val DELETE = "delete"

    /** The path popup of a destination: this, then the destination's ID. */
    const val PATH = "path:"
}

@Composable
private fun HostContent(
    host: HostDetails,
    model: HostPageModel,
    net: AppNet,
    activity: MainActivity?,
    onBack: () -> Unit,
    onTerminal: (RemoteTerminal) -> Unit,
    onOpen: (id: String, path: String?) -> Unit,
    onKeys: () -> Unit,
    onEditConfig: () -> Unit,
    onInspect: () -> Unit,
) {
    val profile = host.profile
    val check by model.check.state.collectAsState()
    val busy by model.busy.collectAsState()
    val saved by model.band.collectAsState()
    var popup by rememberSaveable { mutableStateOf<String?>(null) }
    // Counts the returns to the page, so the local network button is read again on each.
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumes++
        onPauseOrDispose {}
    }
    val noRecords = remember { MutableStateFlow(emptyList<SshSessionRecord>()) }
    val records by (net.events?.sessions ?: noRecords).collectAsState()
    val endpoints by net.endpoints.all.collectAsState()
    val sessions =
        remember(records, endpoints, host.aliases) { SessionSummary.of(records, endpoints, host.aliases.keys) }
    val place =
        remember(profile.alias, resumes) {
            FeedbackPlace(profile.alias, net.sftpRequestTimeout.seconds) {
                activity?.localNetwork?.action() ?: FeedbackAction.TryAgain
            }
        }
    val onCheckAction: (FeedbackAction) -> Unit = { action ->
        when (action) {
            FeedbackAction.TryAgain, FeedbackAction.Reconnect -> {
                model.check.check()
            }

            FeedbackAction.RequestPermission -> {
                activity?.localNetwork?.request()
            }

            FeedbackAction.OpenSettings -> {
                activity?.localNetwork?.openSettings()
            }

            FeedbackAction.CancelOther -> {
                (check.row as? CheckRow.Queued)?.ahead?.let(model.check::cancelAhead)
            }

            FeedbackAction.Cancel,
            FeedbackAction.SetShell,
            FeedbackAction.EditConfig,
            FeedbackAction.GoToRemote,
            FeedbackAction.Reload,
            FeedbackAction.RemoveFromHosts,
            FeedbackAction.FinishDelete,
            -> {}
        }
    }
    Box(Modifier.fillMaxSize()) {
        PageFrame(profile.alias, onBack, busy = busy, onMore = { popup = Popup.MORE }) {
            RowList {
                val toConfig: (FeedbackAction) -> Unit = { if (it == FeedbackAction.EditConfig) onEditConfig() }
                problemBands(host, toConfig)
                saved?.let { band ->
                    item(key = "saved") { FeedbackBand(band, onAction = toConfig, onClose = model::closeBand) }
                }
                checkBands(check, host, place, onCheckAction, model.check::closeBand)
                item(key = "connection") { GroupHeading(stringResource(R.string.host_connection_heading)) }
                item(key = "check") {
                    CheckRowView(check.row, profile.alias, busy, model.check::check, model.check::cancel)
                }
                item(key = "open") { GroupHeading(stringResource(R.string.host_open_heading), rule = true) }
                destinationRows(busy) { destination ->
                    when {
                        destination == ShellDestination -> {
                            onTerminal(
                                RemoteTerminal(net.connections, profile.id, profile.alias),
                            )
                        }

                        destination == WorkspacesDestination -> {
                            popup = destination.id
                        }

                        destination.needsPath -> {
                            popup = Popup.PATH + destination.id
                        }

                        else -> {
                            onOpen(destination.id, null)
                        }
                    }
                }
                item(key = "settings-check") {
                    ListRow(
                        name = stringResource(R.string.host_check_settings),
                        icon = TastyIcons.settings,
                        detail = stringResource(R.string.host_check_settings_sub),
                        chevron = true,
                        onClick = onInspect,
                    )
                }
                item(key = "profile") { GroupHeading(stringResource(R.string.host_profile_heading), rule = true) }
                item(key = "shell") {
                    val auto = profile.shell == ProfileShell.AUTO
                    val sub = if (auto) R.string.host_shell_auto_sub else R.string.host_shell_set_sub
                    ListRow(
                        name = stringResource(R.string.host_shell),
                        icon = TastyIcons.terminal,
                        detail = stringResource(sub),
                        end = { RowValue(shellValue(profile.shell), mono = true) },
                        held = popup == Popup.SHELL,
                        enabled = !busy,
                        reason = stringResource(R.string.host_busy).takeIf { busy },
                        onClick = { popup = Popup.SHELL },
                    )
                }
                keyRows(host, busy, popup == Popup.ADD_KEY, model::removeKey, onKeys) { popup = Popup.ADD_KEY }
                item(key = "sessions") { GroupHeading(stringResource(R.string.remote_sessions_heading), rule = true) }
                item(key = "summary") {
                    val open = sessions.openByProfile[profile.id] ?: 0
                    val closed = sessions.closedByProfile[profile.id] ?: 0
                    if (open + closed == 0) {
                        ListRow(name = stringResource(R.string.remote_host_no_sessions))
                    } else {
                        ListRow(
                            name = stringResource(R.string.remote_sessions_summary, open, closed),
                            detail = stringResource(R.string.remote_sessions_note),
                        )
                    }
                }
            }
        }
        if (popup == WorkspacesDestination.id) {
            WorkspacePicker(net, profile.id, profile.alias, onTerminal) { popup = null }
        }
        HostPopups(host, model, popup) { popup = it }
        popup?.takeIf { it.startsWith(Popup.PATH) }?.let { open ->
            val destination = RemoteDestinations.find(open.removePrefix(Popup.PATH))
            val prompt = destination?.pathPrompt
            if (destination == null || prompt == null) {
                // A destination this build does not have, or one that asks for no path.
                LaunchedEffect(open) { popup = null }
            } else {
                InputPopup(
                    title = stringResource(prompt.title),
                    initial = "",
                    placeholder = stringResource(prompt.hint),
                    confirmLabel = stringResource(prompt.confirm),
                    cancelLabel = stringResource(R.string.cancel),
                    onConfirm = { path ->
                        // Closed first: the page stays under what opens over it.
                        popup = null
                        onOpen(destination.id, path)
                    },
                    onDismiss = { popup = null },
                )
            }
        }
        check.userName?.let { proposal ->
            UserNamePopup(
                proposal = proposal,
                onUser = model.check::giveUser,
                onEditConfig = onEditConfig,
                onDismiss = model.check::closeUserName,
            )
        }
    }
}

/**
 * The rows of the Open group: one for each destination this build registers
 * ([RemoteDestinations.all]), in its order, none when there is none. While the host is saved they
 * are not available.
 */
private fun LazyListScope.destinationRows(
    busy: Boolean,
    onOpen: (RemoteDestination) -> Unit,
) {
    val destinations = RemoteDestinations.all
    if (destinations.isEmpty()) return
    items(destinations, key = { "open-${it.id}" }) { destination ->
        ListRow(
            name = stringResource(destination.label),
            icon = destination.icon,
            detail = stringResource(destination.detail),
            chevron = true,
            enabled = !busy,
            reason = stringResource(R.string.host_busy).takeIf { busy },
            onClick = { onOpen(destination) },
        )
    }
}

/** The host's problems, each with what to do, on top of the page. */
private fun LazyListScope.problemBands(
    host: HostDetails,
    onAction: (FeedbackAction) -> Unit,
) {
    host.problems.forEachIndexed { index, problem ->
        item(key = "problem-$index") { FeedbackBand(problemFeedback(problem), onAction = onAction) }
    }
}

/** The bands of the connection check: the attempt it waits behind, then its last result. */
private fun LazyListScope.checkBands(
    check: CheckState,
    host: HostDetails,
    place: FeedbackPlace,
    onAction: (FeedbackAction) -> Unit,
    onClose: () -> Unit,
) {
    val queued = (check.row as? CheckRow.Queued)?.ahead
    if (queued != null) {
        item(key = "queued") {
            FeedbackBand(queuedFeedback(queued, host.aliases), onAction = onAction)
        }
    }
    val band = check.band ?: return
    item(key = "check-band") {
        val feedback = checkFeedback(band, place) ?: return@item
        FeedbackBand(
            feedback,
            onAction = onAction,
            onClose = onClose,
            enabled = { action -> action != FeedbackAction.Reconnect || band != CheckBand.NoNetwork(back = false) },
        )
    }
}

/**
 * The connection row: Check connection with the last result on its detail line, or while a check
 * runs, a progress row with Cancel. While the host is saved it is not available.
 */
@Composable
private fun CheckRowView(
    row: CheckRow,
    alias: String,
    busy: Boolean,
    onCheck: () -> Unit,
    onCancel: () -> Unit,
) {
    if (row.inProgress) {
        val label =
            if (row is CheckRow.Queued) {
                stringResource(R.string.conn_queued_title)
            } else {
                stringResource(R.string.conn_opening, alias)
            }
        ProgressRow(label, cancel = { FrameButton(stringResource(R.string.btn_cancel), onCancel) })
        return
    }
    val (detail, tone) =
        when (row) {
            CheckRow.Ok -> R.string.host_check_ok to T.accentSuccessRaised
            CheckRow.Failed -> R.string.host_check_failed to T.accentDangerRaised
            CheckRow.Cancelled -> R.string.conn_cancelled to null
            CheckRow.Closed -> R.string.conn_background_title to null
            CheckRow.Never, CheckRow.Opening, is CheckRow.Queued -> R.string.host_check_never to null
        }
    ListRow(
        name = stringResource(R.string.host_check_connection),
        icon = TastyIcons.refresh,
        detail = stringResource(detail),
        detailTone = tone,
        enabled = !busy,
        reason = stringResource(R.string.host_busy).takeIf { busy },
        onClick = onCheck,
    )
}

/**
 * The keys group: a row for each key the host uses, with its remove button and a mark when the
 * key is no longer stored; then Add key, not available at the key limit, when every stored key is
 * on the host or when the stored keys cannot be read. With no key stored at all, Add key opens
 * the Keys page ([onKeys]) to create one.
 */
private fun LazyListScope.keyRows(
    host: HostDetails,
    busy: Boolean,
    adding: Boolean,
    onRemove: (String) -> Unit,
    onKeys: () -> Unit,
    onAdd: () -> Unit,
) {
    val keys = host.profile.keyNames
    val missing =
        host.problems
            .filterIsInstance<HostProblem.MissingKey>()
            .map { it.name }
            .toSet()
    item(key = "keys") { GroupHeading(stringResource(R.string.host_keys_heading), rule = true) }
    if (keys.isEmpty()) {
        item(key = "no-keys") { ListRow(name = stringResource(R.string.host_keys_none)) }
    }
    items(keys, key = { "key-$it" }) { name ->
        val mark = stringResource(R.string.problem_missing_key_short)
        val end: (@Composable RowScope.() -> Unit)? =
            if (name in missing) {
                { Mark(mark, tone = MarkTone.Warning) }
            } else {
                null
            }
        ListRow(
            name = name,
            icon = TastyIcons.lock,
            nameKind = LineKind.Mono,
            end = end,
            button = {
                RowButton(
                    TastyIcons.close,
                    stringResource(R.string.host_remove_key, name),
                    onClick = { onRemove(name) },
                    enabled = !busy,
                )
            },
        )
    }
    item(key = "add-key") {
        val limit = keys.size >= HostProblems.MAX_KEYS
        val others = host.otherKeys
        val noneStored = others != null && !host.anyStored
        val reason =
            when {
                limit -> stringResource(R.string.host_add_key_limit)
                others == null -> stringResource(R.string.host_add_key_unreadable)
                others.isEmpty() && !noneStored -> stringResource(R.string.host_add_key_none_left)
                busy -> stringResource(R.string.host_busy)
                else -> null
            }
        ListRow(
            name = stringResource(R.string.host_add_key),
            icon = TastyIcons.plus,
            detail = stringResource(R.string.host_add_key_no_stored).takeIf { noneStored },
            chevron = noneStored && reason == null,
            enabled = reason == null,
            reason = reason,
            held = adding,
            onClick = if (noneStored) onKeys else onAdd,
        )
    }
}

/** The popups the page opened: More, the shell list, Add key, Rename and Delete. */
@Composable
private fun HostPopups(
    host: HostDetails,
    model: HostPageModel,
    popup: String?,
    show: (String?) -> Unit,
) {
    val profile = host.profile
    val close = { show(null) }
    when (popup) {
        Popup.MORE -> {
            ListPopup(
                title = profile.alias,
                items =
                    listOf(
                        PopupItem.Action(stringResource(R.string.host_rename)) { show(Popup.RENAME) },
                        PopupItem.Action(stringResource(R.string.host_delete), rule = true) { show(Popup.DELETE) },
                    ),
                onDismiss = close,
            )
        }

        Popup.SHELL -> {
            ListPopup(
                title = stringResource(R.string.host_shell_popup_title),
                items =
                    ProfileShell.entries.map { shell ->
                        PopupItem.Action(shellValue(shell), current = shell == profile.shell) { model.setShell(shell) }
                    },
                onDismiss = close,
            )
        }

        Popup.ADD_KEY -> {
            ListPopup(
                title = stringResource(R.string.host_add_key_popup_title),
                items =
                    host.otherKeys.orEmpty().map { name ->
                        if (name in host.deleting) {
                            PopupItem.Action(stringResource(R.string.host_key_deleting_row, name), enabled = false) {}
                        } else {
                            PopupItem.Action(name) { model.addKey(name) }
                        }
                    },
                onDismiss = close,
            )
        }

        Popup.RENAME -> {
            InputPopup(
                title = stringResource(R.string.rename_host_title),
                initial = profile.alias,
                placeholder = stringResource(R.string.rename_host_hint),
                confirmLabel = stringResource(R.string.rename_host_ok),
                cancelLabel = stringResource(R.string.cancel),
                onConfirm = model::rename,
                onDismiss = close,
            )
        }

        Popup.DELETE -> {
            DeletePopup(profile.alias, onDelete = model::delete, onDismiss = close)
        }
    }
}

/** Asks before the host [alias] is deleted from the app's hosts. */
@Composable
private fun DeletePopup(
    alias: String,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    PopupFrame(stringResource(R.string.delete_host_title), onDismiss) { room ->
        PopupBody(room) { BodyText(stringResource(R.string.delete_host_body, alias)) }
        PopupActions(
            stringResource(R.string.cancel) to onDismiss,
            stringResource(R.string.delete_host_ok) to {
                onDismiss()
                onDelete()
            },
        )
    }
}

/** A problem of the host as a band: its short name, then what to do. */
fun problemFeedback(problem: HostProblem): Feedback {
    val body =
        when (problem) {
            HostProblem.NotDestination -> words(R.string.problem_alias_long)
            HostProblem.TooManyKeys -> words(R.string.problem_keys_long)
            is HostProblem.MissingKey -> words(R.string.problem_missing_key_long, problem.name)
        }
    // An alias SSH cannot use is changed in its Host block.
    val actions = if (problem == HostProblem.NotDestination) listOf(FeedbackAction.EditConfig) else emptyList()
    return Feedback(FeedbackTone.Warning, title = words(problem.short), body = body, actions = actions)
}

/**
 * The band of a check that waits behind [ahead]: which screen connects to which host
 * ([aliases] by profile ID), and a button to cancel it. A screen or host it cannot name leaves
 * only the title.
 */
fun queuedFeedback(
    ahead: AttemptInfo,
    aliases: Map<String, String>,
): Feedback {
    val kind = ownerKind(ahead)
    val alias = aliases[ahead.profileId]
    val body = if (kind != null && alias != null) words(R.string.conn_queued_body, words(kind.label), alias) else null
    return Feedback(
        FeedbackTone.Info,
        title = words(R.string.conn_queued_title).takeIf { body == null },
        body = body,
        actions = listOf(FeedbackAction.CancelOther),
    )
}

/** The words and buttons of a check's band, or null for a failure that shows nothing. */
fun checkFeedback(
    band: CheckBand,
    place: FeedbackPlace,
): Feedback? {
    val reconnect = listOf(FeedbackAction.Reconnect)
    return when (band) {
        is CheckBand.Failure -> {
            openFeedback(band.failure, place)
        }

        is CheckBand.UserNotWritten -> {
            sshFileFeedback(band.failure)
        }

        is CheckBand.Background -> {
            Feedback(FeedbackTone.Info, words(R.string.conn_reopenable_title), words(R.string.conn_background_body))
        }

        is CheckBand.NoNetworkWaiting -> {
            Feedback(FeedbackTone.Warning, words(R.string.conn_no_network_title), words(R.string.conn_no_network_wait))
        }

        is CheckBand.NoNetwork -> {
            if (band.back) {
                Feedback(
                    FeedbackTone.Info,
                    words(R.string.conn_reopenable_title),
                    words(R.string.conn_network_back_body),
                    actions = reconnect,
                )
            } else {
                Feedback(
                    FeedbackTone.Warning,
                    words(R.string.conn_no_network_title),
                    words(R.string.conn_no_network_closed),
                    actions = reconnect,
                )
            }
        }

        is CheckBand.NetworkChanged -> {
            Feedback(FeedbackTone.Warning, words(R.string.conn_network_changed_title), actions = reconnect)
        }
    }
}
