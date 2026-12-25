package dev.tasty.android.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.LanguageSetting
import dev.tasty.android.settings.transfer.ExportForm
import dev.tasty.android.settings.transfer.ExportProblem
import dev.tasty.android.settings.transfer.SettingsTransfer
import dev.tasty.android.ui.languageLabel
import dev.tasty.android.ui.parts.Band
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.FormBar
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.RowValue
import io.github.tasty_terminal.tasty.R
import uniffi.tasty_account.limits

/**
 * Settings › Import and export › Export settings: a check row for each part of the settings, and Save
 * to file. The document is made before the system asks where it goes, so what cannot be saved is
 * said here and no file is made.
 */
@Composable
internal fun ExportPage(
    nav: SettingsNav,
    transfer: SettingsTransfer,
    open: ExportForm?,
) {
    // Kept by the page as well: the process can end while the system asks for the file.
    var kept by rememberSaveable { mutableStateOf(ExportedSection.entries.map { it.id }) }
    val before = ExportedSection.entries.filter { it.id in kept }.toSet()
    LaunchedEffect(Unit) { transfer.openExport(before) }
    LaunchedEffect(open?.chosen) { open?.let { form -> kept = form.chosen.map { it.id } } }
    val form = open ?: ExportForm(before)
    val fileName = stringResource(R.string.transfer_file_name)
    val exporter =
        // The system adds the ending of a type it knows, so this one leaves the name as it is.
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            if (uri != null) {
                transfer.save(uri, before)
                nav.upTo(SettingsPage.Transfer)
            }
        }
    val ready = form.made.takeIf { form.asks }
    LaunchedEffect(ready) { if (ready != null && transfer.ask(ready)) exporter.launch(fileName) }
    val list = rememberLazyListState()
    // What went wrong is over the rows.
    LaunchedEffect(form.problem) { if (form.problem != null) list.scrollToItem(0) }
    val draft by AppSettings.of(LocalContext.current).keyDraft.collectAsStateWithLifecycle()
    PageFrame(
        stringResource(R.string.transfer_export),
        onBack = nav::up,
        bar = {
            FormBar {
                FrameButton(
                    stringResource(R.string.transfer_save_file),
                    transfer::makeDocument,
                    primary = true,
                    enabled = form.chosen.isNotEmpty(),
                )
            }
        },
    ) {
        val limit = limits().documentBytes.toLong()
        RowList(state = list) {
            form.problem?.let { item { ProblemBand(it, fileName, transfer::closeProblem) } }
            if (draft != null && ExportedSection.Keybindings in form.chosen) {
                item { Band(tone = FeedbackTone.Info, text = stringResource(R.string.transfer_draft_export)) }
            }
            item { SummaryText(stringResource(R.string.transfer_plain)) }
            for (section in ExportedSection.entries) {
                item {
                    ListRow(
                        sectionName(section),
                        checked = section in form.chosen,
                        detail = nowOf(section),
                        end = form.sizes[section]?.let { { RowValue(sizeBeside(it, limit)) } },
                    ) { transfer.toggleExport(section) }
                }
            }
        }
    }
}

@Composable
private fun ProblemBand(
    problem: ExportProblem,
    fileName: String,
    onClose: () -> Unit,
) {
    when (problem) {
        is ExportProblem.TooLarge -> {
            val limit = shortSize(limits().documentBytes.toLong())
            Band(
                tone = FeedbackTone.Error,
                title = stringResource(R.string.transfer_over_title),
                text = stringResource(R.string.transfer_over_body, sizeOver(problem.size), limit),
                onClose = onClose,
            )
        }

        is ExportProblem.NotMade -> {
            NotSavedBand(stringResource(R.string.transfer_not_made), fileName, problem.detail, onClose)
        }

        ExportProblem.NothingLeft -> {
            NotSavedBand(stringResource(R.string.transfer_none_out), fileName, detail = null, onClose)
        }
    }
}

/** What this device has of [section], in a few words. */
@Composable
private fun nowOf(section: ExportedSection): String {
    val context = LocalContext.current
    val settings = AppSettings.of(context)
    return when (section) {
        ExportedSection.Language -> {
            languageLabel(LanguageSetting.of(context).current())
        }

        ExportedSection.Layouts -> {
            val layouts by settings.layouts.collectAsStateWithLifecycle()
            pluralStringResource(R.plurals.count_active, layouts.active.size, layouts.active.size)
        }

        ExportedSection.Keybindings -> {
            val keys by settings.keys.collectAsStateWithLifecycle()
            keys.preset()?.label ?: stringResource(R.string.keybind_preset_custom)
        }

        ExportedSection.EasyControls -> {
            val easy by settings.easy.collectAsStateWithLifecycle()
            pluralStringResource(R.plurals.count_buttons, easy.buttons.size, easy.buttons.size)
        }

        ExportedSection.KeyRemote -> {
            val pad by settings.pad.collectAsStateWithLifecycle()
            pluralStringResource(R.plurals.count_keys, pad.count, pad.count)
        }
    }
}
