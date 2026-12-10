package dev.tasty.android.ui.remote

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import dev.tasty.android.AppNet
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.Form
import dev.tasty.android.ui.parts.FormBar
import dev.tasty.android.ui.parts.FormField
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.LineKind
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.RowValue
import io.github.tasty_terminal.tasty.R

/** The keyboard of a field typed as it is written: no corrections, no capitals. */
private fun literal(type: KeyboardType = KeyboardType.Text) =
    KeyboardOptions(
        capitalization = KeyboardCapitalization.None,
        autoCorrectEnabled = false,
        keyboardType = type,
        imeAction = ImeAction.Next,
    )

/**
 * The Add host page: the alias, HostName, User and Port, then the four steps that add the host.
 * Each field says why its value is refused, and Add waits for an alias and a HostName that are
 * taken. When every step ended with the values entered, the new host's page opens in place of
 * this one ([onAdded]); otherwise the page shows what to do next.
 */
@Composable
fun AddHostPage(
    onBack: () -> Unit,
    onAdded: (profileId: String) -> Unit,
) {
    val context = LocalContext.current
    val net = remember(context) { AppNet.of(context) }
    val model = rememberPageModel { AddHostModel(net) }
    val view by model.view.collectAsState()
    val syncs by model.syncBands.collectAsState()
    val taken by model.aliases.collectAsState()
    val opened by model.opened.collectAsState()
    LaunchedEffect(opened) { opened?.let(onAdded) }
    var alias by rememberSaveable { mutableStateOf("") }
    var hostName by rememberSaveable { mutableStateOf("") }
    var user by rememberSaveable { mutableStateOf("") }
    var port by rememberSaveable { mutableStateOf("") }
    val aliasReason = alias.takeIf { it.isNotEmpty() }?.let { AddHostModel.aliasRefusal(it, taken) }
    val hostReason = AddHostModel.valueRefused(hostName)
    val userReason = AddHostModel.valueRefused(user)
    val portReason = AddHostModel.portRefusal(port)
    val aliasReady = alias.isNotEmpty() && aliasReason == null
    val ready = aliasReady && hostName.isNotEmpty() && !hostReason && !userReason && portReason == null
    val entry = AddEntry(alias, hostName, user, port)
    val bar: @Composable () -> Unit = {
        FormBar {
            when (val state = view) {
                is AddView.Form -> {
                    FrameButton(stringResource(R.string.add_ok), { model.add(entry) }, primary = true, enabled = ready)
                }

                is AddView.Running -> {
                    FrameButton(stringResource(R.string.add_ok), {}, primary = true, enabled = false)
                }

                is AddView.Stopped -> {
                    FrameButton(stringResource(R.string.btn_try_again), model::retry, primary = true)
                }

                is AddView.Finished -> {
                    FrameButton(stringResource(R.string.add_open_host), { onAdded(state.profileId) }, primary = true)
                }
            }
        }
    }
    PageFrame(stringResource(R.string.add_title), onBack, busy = view is AddView.Running, bar = bar) {
        when (val state = view) {
            is AddView.Form -> {
                val valueChars = stringResource(R.string.add_value_chars)
                Form {
                    FormField(
                        stringResource(R.string.add_alias),
                        alias,
                        { alias = it },
                        placeholder = stringResource(R.string.add_alias_hint),
                        invalid = aliasReason != null,
                        reason = aliasReason?.text(),
                        keyboardOptions = literal(),
                    )
                    FormField(
                        stringResource(R.string.add_hostname),
                        hostName,
                        { hostName = it },
                        placeholder = stringResource(R.string.add_hostname_hint),
                        invalid = hostReason,
                        reason = valueChars.takeIf { hostReason },
                        mono = true,
                        keyboardOptions = literal(KeyboardType.Uri),
                    )
                    FormField(
                        stringResource(R.string.add_user),
                        user,
                        { user = it },
                        placeholder = stringResource(R.string.add_user_hint),
                        invalid = userReason,
                        reason = valueChars.takeIf { userReason },
                        mono = true,
                        keyboardOptions = literal(),
                    )
                    FormField(
                        stringResource(R.string.add_port),
                        port,
                        { port = it },
                        placeholder = stringResource(R.string.add_port_hint),
                        invalid = portReason != null,
                        reason = portReason?.text(),
                        mono = true,
                        keyboardOptions = literal(KeyboardType.Number).copy(imeAction = ImeAction.Done),
                    )
                }
            }

            is AddView.Running -> {
                RowList { stepsOf(alias, syncs, model::closeSync, null, StepAt(state.at, failed = false)) }
            }

            is AddView.Stopped -> {
                RowList { stepsOf(alias, syncs, model::closeSync, state.band, StepAt(state.at, failed = true)) }
            }

            is AddView.Finished -> {
                RowList {
                    if (state.differs.isEmpty()) {
                        stepsOf(alias, syncs, model::closeSync, null, StepAt(AddHostModel.STEPS.size, failed = false))
                    } else {
                        differsOf(alias, syncs, model::closeSync, state.differs)
                    }
                }
            }
        }
    }
}

/** The bands of the failed syncs, closable, in step order. */
private fun LazyListScope.syncRows(
    syncs: List<Feedback>,
    onClose: (Feedback) -> Unit,
) {
    syncs.forEachIndexed { index, band ->
        item(key = "sync-$index") { FeedbackBand(band, onAction = {}, onClose = { onClose(band) }) }
    }
}

/** The sync bands, the band of a stop, then the steps under the alias. */
private fun LazyListScope.stepsOf(
    alias: String,
    syncs: List<Feedback>,
    onClose: (Feedback) -> Unit,
    stop: Feedback?,
    at: StepAt,
) {
    syncRows(syncs, onClose)
    if (stop != null) item(key = "stop") { FeedbackBand(stop, onAction = {}) }
    item(key = "alias") { GroupHeading(alias) }
    stepRows("step", AddHostModel.STEPS, at)
}

/** The values in effect that are not the ones entered: each field, what was entered, and the value in effect. */
private fun LazyListScope.differsOf(
    alias: String,
    syncs: List<Feedback>,
    onClose: (Feedback) -> Unit,
    differs: List<AddDiffer>,
) {
    syncRows(syncs, onClose)
    item(key = "differs") {
        FeedbackBand(Feedback(FeedbackTone.Warning, body = words(R.string.add_differs_band)), onAction = {})
    }
    item(key = "alias") { GroupHeading(alias) }
    differs.forEach { differ ->
        item(key = "differ-${differ.label}") {
            ListRow(
                name = stringResource(differ.label),
                detail = stringResource(R.string.add_entered, differ.entered),
                detailKind = LineKind.Mono,
                end = { RowValue(differ.inEffect, mono = true) },
            )
        }
    }
}
