package dev.tasty.android.ui.remote

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import dev.tasty.android.AppNet
import dev.tasty.android.net.WorkspaceTarget
import dev.tasty.android.net.remote.OpenProblem
import dev.tasty.android.net.remote.OverviewState
import dev.tasty.android.net.remote.RemoteTastyState
import dev.tasty.android.terminal.RemoteTerminal
import dev.tasty.android.terminal.connectionMessage
import dev.tasty.android.ui.ListPopup
import dev.tasty.android.ui.PopupItem
import io.github.tasty_terminal.tasty.R

@Composable
internal fun WorkspacePicker(
    net: AppNet,
    profileId: String,
    alias: String,
    onTerminal: (RemoteTerminal) -> Unit,
    dismiss: () -> Unit,
) {
    val link = remember(net, profileId) { net.remoteTasty.open(profileId) }
    DisposableEffect(link) {
        link.connect()
        onDispose { link.close() }
    }
    val state by link.state.collectAsState()
    val overview = (state as? RemoteTastyState.Connected)?.overview
    val listed = overview as? OverviewState.Listed
    val partial = overview as? OverviewState.MissingCapabilities
    val workspaces = (listed?.overview ?: partial?.overview)?.workspaces
    val instance = listed?.instanceId ?: partial?.instanceId
    val loading =
        state == RemoteTastyState.Opening || state == RemoteTastyState.Idle ||
            overview == OverviewState.Loading || overview == OverviewState.Idle
    val held = stringResource(R.string.remote_ws_held)
    val items = mutableListOf<PopupItem>()
    when {
        loading -> {
            items += PopupItem.Heading(stringResource(R.string.conn_opening, alias))
        }

        workspaces == null || instance.isNullOrEmpty() -> {
            val problem = (state as? RemoteTastyState.OpenFailed)?.problem
            val message =
                when (problem) {
                    is OpenProblem.Ssh -> connectionMessage(problem.cause, R.string.remote_ws_failed)

                    is OpenProblem.KeyChanged -> R.string.conn_host_key_rejected

                    is OpenProblem.TooOld, is OpenProblem.Other, is OpenProblem.KeyNotRecorded,
                    OpenProblem.RequestsRefused, null,
                    -> R.string.remote_ws_failed
                }
            items += PopupItem.Heading(stringResource(message))
        }

        workspaces.isEmpty() -> {
            items += PopupItem.Heading(stringResource(R.string.remote_ws_empty))
        }

        else -> {
            for (ws in workspaces) {
                items += PopupItem.Heading(ws.name, rule = items.isNotEmpty())
                val terminals = ws.surfaces.filter { it.kind == "terminal" }
                if (ws.mirror || ws.wsHolder != null || terminals.isEmpty()) {
                    val reason =
                        when {
                            ws.mirror -> stringResource(R.string.remote_ws_mirror)
                            ws.wsHolder != null -> held
                            else -> stringResource(R.string.remote_ws_no_terminal)
                        }
                    items += PopupItem.Action(reason, enabled = false) {}
                } else {
                    for (terminal in terminals) {
                        if (terminal.holder != null) {
                            items += PopupItem.Action(held, enabled = false) {}
                            continue
                        }
                        val title =
                            terminal.title.ifBlank { "#${terminal.id}" }
                        items +=
                            PopupItem.Action(title) {
                                dismiss()
                                onTerminal(
                                    RemoteTerminal(
                                        net.connections,
                                        profileId,
                                        "$alias · ${ws.name} · $title",
                                    ) { cols, rows ->
                                        WorkspaceTarget(instance, ws.id, terminal.id, cols, rows)
                                    },
                                )
                            }
                    }
                }
            }
        }
    }
    items +=
        PopupItem.Action(stringResource(R.string.remote_ws_refresh), enabled = !loading, rule = true) { link.refresh() }
    ListPopup(stringResource(R.string.host_open_workspaces), items, dismiss, sub = alias)
}
