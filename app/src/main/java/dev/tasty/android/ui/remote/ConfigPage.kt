package dev.tasty.android.ui.remote

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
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
import dev.tasty.android.ui.PopupFrame
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.parts.Editor
import dev.tasty.android.ui.parts.FormBar
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.LineKind
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.Mark
import dev.tasty.android.ui.parts.MarkTone
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.ProgressBlock
import dev.tasty.android.ui.parts.ProgressRow
import dev.tasty.android.ui.parts.Reason
import dev.tasty.android.ui.parts.ReasonTone
import dev.tasty.android.ui.parts.RemoteText
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.TitleAction
import io.github.tasty_terminal.tasty.R
import dev.tasty.android.ui.TastyTokens as T

/** What the discard confirmation leads to: leaving the page, or reading the file again. */
private object Discard {
    const val LEAVE = "leave"
    const val RELOAD = "reload"
}

/**
 * The SSH config page: the whole config in the editor, saved with the title row's check. A save
 * that went through lists the single-alias `Host` blocks; the picked ones become hosts, each with
 * its result. Leaving with changes, or reading the file again after a conflict, asks first.
 * [onGoRemote] goes back to the Remote page.
 */
@Composable
fun ConfigPage(
    onBack: () -> Unit,
    onGoRemote: () -> Unit,
) {
    val context = LocalContext.current
    val net = remember(context) { AppNet.of(context) }
    val model = rememberPageModel { ConfigPageModel(net) }
    val view by model.view.collectAsState()
    val text by model.text.collectAsState()
    val base by model.base.collectAsState()
    val band by model.band.collectAsState()
    val busy by model.busy.collectAsState()
    var discard by rememberSaveable { mutableStateOf<String?>(null) }
    val changed = view is ConfigView.Editing && text.text != base
    val leave = { if (changed) discard = Discard.LEAVE else onBack() }
    val reload = { if (changed) discard = Discard.RELOAD else model.reload() }
    val save =
        TitleAction(TastyIcons.check, stringResource(R.string.config_save), enabled = changed && !busy) { model.save() }
    val onAction: (FeedbackAction) -> Unit = { action -> if (action == FeedbackAction.Reload) reload() }
    Box(Modifier.fillMaxSize()) {
        PageFrame(
            stringResource(R.string.config_title),
            leave,
            actions = listOf(save),
            busy = busy || view is ConfigView.Loading,
            bar = configBar(view, model, onGoRemote),
        ) {
            when (val state = view) {
                is ConfigView.Loading -> {
                    ProgressBlock(stringResource(R.string.config_loading))
                }

                is ConfigView.Failed -> {
                    FeedbackReplace(state.feedback, onAction = { model.reload() })
                }

                is ConfigView.Editing -> {
                    band?.let { FeedbackBand(it, onAction = onAction, onClose = model::closeBand) }
                    Editor(
                        text,
                        model::edit,
                        Modifier.weight(1f),
                        placeholder = stringResource(R.string.config_empty_hint),
                        // What is typed while a save runs would be in neither the file nor the editor after it.
                        readOnly = busy,
                    )
                }

                is ConfigView.Blocks -> {
                    RowList {
                        band?.let { shown ->
                            item(key = "band") { FeedbackBand(shown, onAction = onAction, onClose = model::closeBand) }
                        }
                        blockRows(state, model::toggle)
                    }
                }

                is ConfigView.Adding -> {
                    RowList {
                        item(key = "heading") { GroupHeading(stringResource(R.string.config_hosts_heading)) }
                        items(state.results, key = { "added-" + it.alias }) { added ->
                            AddResultRow(added, state.running)
                        }
                    }
                }
            }
        }
        when (discard) {
            Discard.LEAVE -> DiscardPopup(onDiscard = onBack, onDismiss = { discard = null })
            Discard.RELOAD -> DiscardPopup(onDiscard = model::reload, onDismiss = { discard = null })
        }
    }
}

/** The bottom bar: Add with the picked count after a save, Go to Remote and Try again after adding. */
private fun configBar(
    view: ConfigView,
    model: ConfigPageModel,
    onGoRemote: () -> Unit,
): (@Composable () -> Unit)? =
    when (view) {
        is ConfigView.Blocks -> {
            {
                val count = view.picked.size
                FormBar {
                    FrameButton(
                        pluralStringResource(R.plurals.config_add_selected, count, count),
                        model::add,
                        primary = true,
                        enabled = count > 0,
                    )
                }
            }
        }

        is ConfigView.Adding -> {
            {
                val failed = view.results.any { it.failure != null }
                FormBar {
                    FrameButton(
                        stringResource(R.string.btn_go_remote),
                        onGoRemote,
                        primary = !failed,
                        enabled = !view.running,
                    )
                    if (failed) {
                        FrameButton(
                            stringResource(R.string.btn_try_again),
                            model::retry,
                            primary = true,
                            enabled = !view.running,
                        )
                    }
                }
            }
        }

        is ConfigView.Loading, is ConfigView.Failed, is ConfigView.Editing -> {
            null
        }
    }

/**
 * The blocks that can become hosts, each picked with its check box; a block already a host or
 * whose alias cannot be used stays in place, not available, and says why.
 */
private fun LazyListScope.blockRows(
    view: ConfigView.Blocks,
    onToggle: (String) -> Unit,
) {
    item(key = "heading") { GroupHeading(stringResource(R.string.config_hosts_heading)) }
    items(view.blocks, key = { "block-" + it.alias }) { block ->
        val refusal = block.refusal
        ListRow(
            name = block.alias,
            nameKind = LineKind.Mono,
            checked = refusal == null && block.alias in view.picked,
            enabled = refusal == null,
            reason = refusal?.let { stringResource(it) },
            onClick = if (refusal == null) ({ onToggle(block.alias) }) else null,
        )
    }
    if (view.blocks.none { it.refusal == null }) {
        item(key = "none") { ListRow(name = stringResource(R.string.config_hosts_none)) }
    }
}

/**
 * The result of adding the host of one alias: Added or Not added at the row's end, and for one
 * not added, the kind's words and the failure's own text under it. While adding runs, a progress
 * row.
 */
@Composable
private fun AddResultRow(
    added: AliasAdded,
    running: Boolean,
) {
    val failure = added.failure
    if (running && failure == null) {
        ProgressRow(added.alias)
        return
    }
    val mark = stringResource(if (failure == null) R.string.config_add_done else R.string.config_add_failed)
    ListRow(
        name = added.alias,
        icon = TastyIcons.remote,
        end = { Mark(mark, tone = if (failure == null) MarkTone.Success else MarkTone.Danger) },
    )
    if (failure == null) return
    Column(
        Modifier
            .fillMaxWidth()
            .padding(
                start = T.androidPopupPaddingX + T.iconSizeMd + T.spaceMd,
                end = T.androidPopupPaddingX,
                bottom = T.spaceSm,
            ),
    ) {
        failure.title?.let { Reason(it.text(), tone = ReasonTone.Error) }
        failure.detail?.let { detail ->
            RemoteText(stringResource(detail.source.label), detail.text, Modifier.padding(top = T.spaceXs))
        }
    }
}

/** Asks before edits to SSH config are dropped. */
@Composable
private fun DiscardPopup(
    onDiscard: () -> Unit,
    onDismiss: () -> Unit,
) {
    PopupFrame(stringResource(R.string.discard_title), onDismiss) { room ->
        PopupBody(room) { BodyText(stringResource(R.string.discard_body)) }
        PopupActions(
            stringResource(R.string.discard_keep) to onDismiss,
            stringResource(R.string.discard_ok) to {
                onDismiss()
                onDiscard()
            },
        )
    }
}
