package dev.tasty.android.ui.remote

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.tasty.android.AppNet
import dev.tasty.android.ui.InputPopup
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.LineKind
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.Mark
import dev.tasty.android.ui.parts.MarkTone
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.ProgressBlock
import dev.tasty.android.ui.parts.Reason
import dev.tasty.android.ui.parts.RemoteText
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.RowValue
import io.github.tasty_terminal.tasty.R
import uniffi.tasty_net.ConfigFileRecord
import uniffi.tasty_net.ConfigFileStateKind
import uniffi.tasty_net.ResolverStateKind
import uniffi.tasty_net.SelectedBackendReasonKind
import uniffi.tasty_net.SelectedBackendRecord
import uniffi.tasty_net.SettingEntry
import uniffi.tasty_net.SshBackendChoiceRecord
import uniffi.tasty_net.SshBackendKindRecord
import uniffi.tasty_net.SshInspectionRecord
import dev.tasty.android.ui.TastyTokens as T

/**
 * The settings check page of a host: what SSH config resolves for it, read without connecting.
 * The destination and each ProxyJump hop, the notes on resolving them, Tasty's own SSH settings,
 * the backend and the config files read. A refusal, a destination that cannot be decided yet, or
 * a host that did not register shows as a band over the rest. Check a command reads for that
 * exact command; a page that hands its own [command] in opens with Check a command asking for it.
 */
@Composable
fun InspectPage(
    profileId: String,
    onBack: () -> Unit,
    command: String? = null,
) {
    val context = LocalContext.current
    val net = remember(context) { AppNet.of(context) }
    val model = rememberPageModel { InspectModel(net, profileId) }
    val view by model.view.collectAsState()
    val alias by model.alias.collectAsState()
    var open by rememberSaveable { mutableStateOf(false) }
    var asking by rememberSaveable { mutableStateOf(InspectModel.asksFirst(command)) }
    val onAction: (FeedbackAction) -> Unit = { if (it == FeedbackAction.TryAgain) model.retry() }
    Box(Modifier.fillMaxSize()) {
        PageFrame(
            stringResource(R.string.inspect_title),
            onBack,
            sub = alias.ifEmpty { null },
            busy = view is InspectView.Reading,
        ) {
            when (val state = view) {
                is InspectView.Reading -> {
                    ProgressBlock(stringResource(R.string.inspect_reading))
                }

                is InspectView.Failed -> {
                    FeedbackReplace(state.feedback, onAction = onAction)
                }

                is InspectView.Read -> {
                    RowList {
                        state.band?.let { band -> item(key = "band") { FeedbackBand(band, onAction = onAction) } }
                        targetRows(state.record)
                        settingRows(state.record.settings, open) { open = !open }
                        backendRows(state.record)
                        fileRows(state.record)
                        item(key = "exec") {
                            ListRow(
                                name = stringResource(R.string.inspect_exec),
                                icon = TastyIcons.terminal,
                                detail = stringResource(R.string.inspect_exec_sub),
                                chevron = true,
                                rule = true,
                                held = asking,
                                onClick = { asking = true },
                            )
                        }
                    }
                }
            }
        }
        if (asking) {
            InputPopup(
                title = stringResource(R.string.inspect_exec),
                initial = InspectModel.execInitial(command),
                placeholder = stringResource(R.string.inspect_exec_hint),
                confirmLabel = stringResource(R.string.inspect_exec_ok),
                cancelLabel = stringResource(R.string.cancel),
                onConfirm = model::checkCommand,
                onDismiss = { asking = false },
                literal = true,
                // The command is checked as it was typed: a Match command may tell commands apart by their spaces.
                trim = false,
            )
        }
    }
}

/** The text that came with the reading, under Details. */
@Composable
private fun DetailsBlock(lines: List<String>) {
    RemoteText(
        stringResource(R.string.text_details),
        lines.joinToString("\n"),
        Modifier.fillMaxWidth().padding(horizontal = T.androidPopupPaddingX, vertical = T.spaceSm),
    )
}

/** A keyword and its value in effect, or Not set. */
@Composable
private fun ValueRow(
    keyword: String,
    value: String?,
) {
    val shown = value ?: stringResource(R.string.inspect_value_unset)
    ListRow(name = keyword, nameKind = LineKind.Mono, end = { RowValue(shown, mono = value != null) })
}

/** The destination, then one group for each ProxyJump hop, then the destination's notes. */
private fun LazyListScope.targetRows(record: SshInspectionRecord) {
    val target = record.target ?: return
    val resolved = target.resolved
    if (resolved != null) {
        item(key = "target") { GroupHeading(stringResource(R.string.inspect_target_heading)) }
        item(key = "target-host") { ValueRow("HostName", resolved.hostname) }
        item(key = "target-port") { ValueRow("Port", resolved.port.toString()) }
        item(key = "target-user") { ValueRow("User", resolved.user) }
        resolved.proxyJump.forEachIndexed { index, hop ->
            item(key = "hop-$index") {
                GroupHeading(stringResource(R.string.inspect_hop_heading, index + 1), rule = true)
            }
            item(key = "hop-$index-host") { ValueRow("HostName", hop.hostname) }
            item(key = "hop-$index-port") { ValueRow("Port", hop.port.toString()) }
            item(key = "hop-$index-user") { ValueRow("User", hop.user.ifEmpty { null }) }
        }
    }
    if (target.notes.isNotEmpty()) {
        item(key = "notes") { GroupHeading(stringResource(R.string.inspect_notes_heading), rule = true) }
        item(key = "notes-text") { DetailsBlock(target.notes.map(InspectModel::noteLine)) }
    }
}

/** Tasty's own SSH settings: eight rows, then Show all. */
private fun LazyListScope.settingRows(
    settings: List<SettingEntry>,
    open: Boolean,
    onFold: () -> Unit,
) {
    item(key = "settings") { GroupHeading(stringResource(R.string.inspect_settings_heading), rule = true) }
    val shown = if (open) settings else settings.take(InspectModel.FOLD)
    shown.forEachIndexed { index, setting ->
        item(key = "setting-$index") {
            ListRow(
                name = setting.key,
                nameKind = LineKind.Mono,
                detail = setting.value.ifEmpty { "-" },
                detailKind = if (setting.value.startsWith("/")) LineKind.Path else LineKind.Mono,
                end = { RowValue(sourceText(setting.source)) },
            )
        }
    }
    if (settings.size > InspectModel.FOLD) {
        item(key = "settings-fold") {
            val label =
                if (open) {
                    stringResource(R.string.text_show_less)
                } else {
                    pluralStringResource(R.plurals.text_show_all, settings.size, settings.size)
                }
            ListRow(name = label, icon = if (open) TastyIcons.chevronUp else TastyIcons.chevronDown, onClick = onFold)
        }
    }
}

/** Where a setting's value comes from, in words; a source this version has no words for, as it is. */
@Composable
private fun sourceText(source: String): String =
    when (source) {
        "default" -> stringResource(R.string.inspect_source_default)
        "configured" -> stringResource(R.string.inspect_source_configured)
        "os_default" -> stringResource(R.string.inspect_source_os)
        else -> source
    }

/** The backend chosen, or the one the settings would choose for a host refused before reading; why; the resolver. */
private fun LazyListScope.backendRows(record: SshInspectionRecord) {
    val chosen = (record.backend as? SshBackendChoiceRecord.Selected)?.selected
    val backend: SelectedBackendRecord? = chosen ?: record.shownBackend
    item(key = "backend") { GroupHeading(stringResource(R.string.inspect_backend_heading), rule = true) }
    item(key = "backend-chosen") {
        val label = if (chosen != null) R.string.inspect_backend_chosen else R.string.inspect_backend_shown
        val name =
            when (backend?.backend) {
                SshBackendKindRecord.EMBEDDED -> "embedded"
                SshBackendKindRecord.SYSTEM -> "system"
                null -> "-"
            }
        ListRow(name = stringResource(label), end = { RowValue(name, mono = true) })
    }
    if (backend != null) {
        item(key = "backend-why") { ListRow(name = stringResource(R.string.inspect_backend_reason)) }
        item(key = "backend-why-text") {
            val reason =
                when (val why = backend.reason) {
                    is SelectedBackendReasonKind.Configured -> stringResource(R.string.inspect_reason_configured)
                    is SelectedBackendReasonKind.Found -> why.path
                    is SelectedBackendReasonKind.NotFound -> why.searched.joinToString(", ")
                    is SelectedBackendReasonKind.SystemNotBuilt -> "-"
                }
            Reason(
                reason,
                Modifier
                    .fillMaxWidth()
                    .padding(start = T.androidPopupPaddingX, end = T.androidPopupPaddingX, bottom = T.spaceSm),
            )
        }
    }
    item(key = "resolver") {
        val resolver =
            when (record.resolver) {
                ResolverStateKind.EMBEDDED -> stringResource(R.string.inspect_resolver_builtin)
                ResolverStateKind.EMBEDDED_PREVIEW -> stringResource(R.string.inspect_resolver_reference)
                ResolverStateKind.NOT_BUILT -> "-"
            }
        ListRow(name = stringResource(R.string.inspect_resolver), end = { RowValue(resolver) })
    }
}

/** The config files read, each with how it was read; the file notes under them, with a destination only. */
private fun LazyListScope.fileRows(record: SshInspectionRecord) {
    if (record.files.isEmpty()) return
    item(key = "files") { GroupHeading(stringResource(R.string.inspect_files_heading), rule = true) }
    record.files.forEachIndexed { index, file ->
        item(key = "file-$index") { FileRow(file) }
    }
    if (record.target != null && record.fileNotes.isNotEmpty()) {
        item(key = "file-notes") { DetailsBlock(record.fileNotes.map(InspectModel::noteLine)) }
    }
}

@Composable
private fun FileRow(file: ConfigFileRecord) {
    val state = file.state
    val (word, tone) =
        when (state) {
            is ConfigFileStateKind.Loaded -> R.string.inspect_file_read to MarkTone.Success
            is ConfigFileStateKind.Missing -> R.string.inspect_file_missing to MarkTone.Neutral
            is ConfigFileStateKind.Refused -> R.string.inspect_file_refused to MarkTone.Danger
        }
    val refused = state as? ConfigFileStateKind.Refused
    val mark = stringResource(word)
    ListRow(
        name = file.path,
        icon = TastyIcons.file,
        nameKind = LineKind.Path,
        detail =
            refused?.let {
                stringResource(R.string.inspect_file_refused_line, (it.line ?: 0uL).toLong(), it.keyword.orEmpty())
            },
        detailTone = T.accentDangerRaised.takeIf { refused != null },
        end = { Mark(mark, tone = tone) },
    )
}
