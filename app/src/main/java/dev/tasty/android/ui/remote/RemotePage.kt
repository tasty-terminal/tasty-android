package dev.tasty.android.ui.remote

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.tasty.android.AppNet
import dev.tasty.android.core.ProfileShell
import dev.tasty.android.ui.ListPopup
import dev.tasty.android.ui.PopupItem
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.parts.Band
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.LineKind
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.Mark
import dev.tasty.android.ui.parts.MarkTone
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.ProgressBlock
import dev.tasty.android.ui.parts.RemoteText
import dev.tasty.android.ui.parts.Replace
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.TitleAction
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import uniffi.tasty_net.SshSessionCauseKind
import uniffi.tasty_net.SshSessionRecord
import dev.tasty.android.ui.TastyTokens as T

/**
 * The Remote page: the hosts of the app, then the SSH sessions the app opened. A host row opens
 * its host page ([onOpenHost]; null while there is none). [band] is what a page before it ended with, such as a deleted
 * host; [onCloseBand] closes it. The title row's + adds a host ([onAddHost]); More opens the other ways
 * in: the SSH config page ([onEditConfig]) and the Keys page ([onKeys]).
 *
 * The page reads the hosts file each time it is shown. After the app set an unusable hosts file
 * aside, the first page shown says so once, in a band over the empty list; closing it or leaving
 * the page ends it. A file that could not be opened or read stays as it is, and the page shows
 * why in place of the list.
 */
@Composable
fun RemotePage(
    onBack: () -> Unit,
    onOpenHost: ((profileId: String) -> Unit)?,
    band: Feedback?,
    onCloseBand: () -> Unit,
    onKeys: () -> Unit,
    onEditConfig: () -> Unit,
    onAddHost: () -> Unit,
) {
    val context = LocalContext.current
    val net = remember(context) { AppNet.of(context) }
    val note = remember(context) { SetAsideNote.of(context) }
    val load by produceState<HostsLoad>(HostsLoad.Loading, net) {
        value = withContext(Dispatchers.IO) { readHosts(context, note) }
    }
    // Kept across a recreation of the activity; leaving the page drops it.
    var reset by rememberSaveable(stateSaver = SET_ASIDE_SAVER) { mutableStateOf(SetAsideBand()) }
    val setAside = (load as? HostsLoad.Loaded)?.setAside == true
    reset = reset.afterRead(setAside)
    if (reset.takesNote(setAside)) {
        LaunchedEffect(note) { withContext(Dispatchers.IO) { note.take() } }
    }
    val noRecords = remember { MutableStateFlow(emptyList<SshSessionRecord>()) }
    val records by (net.events?.sessions ?: noRecords).collectAsState()
    val endpoints by net.endpoints.all.collectAsState()
    val listed = (load as? HostsLoad.Loaded)?.hosts.orEmpty()
    val profiles = listed.map { it.profile.id }.toSet()
    val sessions = remember(records, endpoints, profiles) { SessionSummary.of(records, endpoints, profiles) }
    var more by rememberSaveable { mutableStateOf(false) }
    val addHost = TitleAction(TastyIcons.plus, stringResource(R.string.remote_add_host), onClick = onAddHost)
    Box(Modifier.fillMaxSize()) {
        PageFrame(
            stringResource(R.string.remote_title),
            onBack,
            actions = listOf(addHost),
            busy = load is HostsLoad.Loading,
            onMore = { more = true },
        ) {
            val resetBand: @Composable () -> Unit = {
                Band(
                    tone = FeedbackTone.Warning,
                    title = stringResource(R.string.remote_profiles_reset_title),
                    text = stringResource(R.string.remote_profiles_reset_body),
                    onClose = { reset = reset.closed() },
                )
            }
            val pastBand: @Composable (Feedback) -> Unit = { FeedbackBand(it, onAction = {}, onClose = onCloseBand) }
            val bands: LazyListScope.() -> Unit = {
                if (reset.shown) item(key = "reset") { resetBand() }
                if (band != null) item(key = "band") { pastBand(band) }
            }
            when (val state = load) {
                is HostsLoad.Loading -> {
                    ProgressBlock(stringResource(R.string.remote_loading))
                }

                is HostsLoad.Failed -> {
                    val kind = profileFileFeedback(state.failure)
                    FeedbackReplace(
                        kind.copy(title = words(R.string.remote_profiles_failed_title), body = kind.title),
                        onAction = {},
                    )
                }

                is HostsLoad.Loaded -> {
                    if (state.hosts.isEmpty()) {
                        // The bands take their own height, and the empty list the rest under them.
                        if (reset.shown) resetBand()
                        if (band != null) pastBand(band)
                        HostsEmpty(onAddHost, onEditConfig)
                    } else {
                        RowList {
                            bands()
                            item(key = "hosts") { GroupHeading(stringResource(R.string.remote_hosts_heading)) }
                            items(state.hosts, key = { "host-" + it.profile.id }) { host ->
                                HostRow(host, sessions, onOpenHost?.let { open -> { open(host.profile.id) } })
                            }
                            sessionRows(sessions, state.hosts)
                        }
                    }
                }
            }
        }
        if (more) {
            ListPopup(
                title = stringResource(R.string.remote_title),
                items =
                    listOf(
                        PopupItem.Action(stringResource(R.string.remote_edit_config), onClick = onEditConfig),
                        PopupItem.Action(stringResource(R.string.remote_keys), onClick = onKeys),
                    ),
                onDismiss = { more = false },
            )
        }
    }
}

private val SET_ASIDE_SAVER =
    listSaver<SetAsideBand, Boolean>(
        save = { listOf(it.shown, it.told) },
        restore = { SetAsideBand(shown = it[0], told = it[1]) },
    )

/** The page's content when there are no hosts: the two ways to add one. */
@Composable
private fun HostsEmpty(
    onAddHost: () -> Unit,
    onEditConfig: () -> Unit,
) {
    Replace(
        title = stringResource(R.string.remote_hosts_empty_title),
        tone = FeedbackTone.Empty,
        glyph = TastyIcons.remote,
        body = stringResource(R.string.remote_hosts_empty_body),
        actions = {
            FrameButton(stringResource(R.string.remote_add_host), onAddHost, primary = true, block = true)
            FrameButton(stringResource(R.string.remote_edit_config), onEditConfig, block = true)
        },
    )
}

/**
 * A host row: the alias with a problem mark after it, and on the detail line the shell when it
 * is not auto, then its open and recently closed sessions, or No sessions.
 */
@Composable
private fun HostRow(
    host: HostEntry,
    sessions: SessionSummary,
    onClick: (() -> Unit)?,
) {
    val profile = host.profile
    val open = sessions.openByProfile[profile.id] ?: 0
    val closed = sessions.closedByProfile[profile.id] ?: 0
    val parts = mutableListOf<String>()
    if (profile.shell != ProfileShell.AUTO) parts += shellValue(profile.shell)
    if (open > 0) parts += pluralStringResource(R.plurals.remote_host_sessions, open, open)
    if (closed > 0) parts += pluralStringResource(R.plurals.remote_host_closed, closed, closed)
    if (open + closed == 0) parts += stringResource(R.string.remote_host_no_sessions)
    val mark = problemMark(host.problems)
    val markEnd: (@Composable () -> Unit)? = mark?.let { text -> { Mark(text, tone = MarkTone.Warning) } }
    ListRow(
        name = profile.alias,
        icon = TastyIcons.remote,
        nameEnd = markEnd,
        detail = parts.joinToString(" · "),
        chevron = onClick != null,
        onClick = onClick,
    )
}

/** The sessions group: a summary, then one row for each recent closing the library keeps. */
private fun LazyListScope.sessionRows(
    sessions: SessionSummary,
    hosts: List<HostEntry>,
) {
    item(key = "sessions") { GroupHeading(stringResource(R.string.remote_sessions_heading), rule = true) }
    item(key = "summary") {
        val closed = sessions.closed.size
        val name =
            if (sessions.open + closed == 0) {
                stringResource(R.string.remote_sessions_none)
            } else {
                stringResource(R.string.remote_sessions_summary, sessions.open, closed)
            }
        ListRow(name = name, detail = stringResource(R.string.remote_sessions_note))
    }
    val aliases = hosts.associate { it.profile.id to it.profile.alias }
    sessions.closed.forEachIndexed { index, session ->
        item(key = "closed-$index") { ClosedRow(session, aliases) }
    }
}

/**
 * A recent closing: the alias of the one host that answers to it, or the session's destination
 * in mono; why it closed; and Can retry when the record says so. A lost connection's detail, as
 * the remote or the connection gave it, shows under the row.
 */
@Composable
private fun ClosedRow(
    session: ClosedSession,
    aliases: Map<String, String>,
) {
    val alias = session.profileId?.let(aliases::get)
    val cause = session.cause
    val detail =
        when (cause) {
            is SshSessionCauseKind.Released -> stringResource(R.string.remote_session_released)
            is SshSessionCauseKind.Lost -> stringResource(R.string.remote_session_lost)
            is SshSessionCauseKind.Other, null -> session.text
        }
    val retryable = cause is SshSessionCauseKind.Lost || session.retryable
    val retryMark = stringResource(R.string.remote_session_retryable)
    val end: (@Composable RowScope.() -> Unit)? =
        if (retryable) {
            { Mark(retryMark, tone = MarkTone.Info) }
        } else {
            null
        }
    ListRow(
        name = alias ?: session.destination,
        nameKind = if (alias == null) LineKind.Mono else LineKind.Plain,
        detail = detail.ifEmpty { null },
        end = end,
    )
    val lost = (cause as? SshSessionCauseKind.Lost)?.detail
    if (!lost.isNullOrBlank()) {
        RemoteText(
            stringResource(R.string.text_from_remote),
            lost,
            Modifier.padding(start = T.androidPopupPaddingX, end = T.androidPopupPaddingX, bottom = T.spaceSm),
        )
    }
}
