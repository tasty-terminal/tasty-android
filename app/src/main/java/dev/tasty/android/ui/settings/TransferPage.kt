package dev.tasty.android.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.tasty.android.settings.transfer.ImportFailure
import dev.tasty.android.settings.transfer.LeftOut
import dev.tasty.android.settings.transfer.ReadProblem
import dev.tasty.android.settings.transfer.SettingsTransfer
import dev.tasty.android.settings.transfer.TransferOutcome
import dev.tasty.android.settings.transfer.TransferState
import dev.tasty.android.settings.transfer.UnfinishedImport
import dev.tasty.android.ui.LocalBesideAnotherApp
import dev.tasty.android.ui.parts.Band
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.ProgressRow
import dev.tasty.android.ui.parts.Reason
import dev.tasty.android.ui.parts.RemoteText
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.lineHeight
import io.github.tasty_terminal.tasty.R
import uniffi.tasty_account.limits
import kotlin.math.roundToInt
import dev.tasty.android.ui.TastyTokens as T

/**
 * Settings › Import and export: the way to the page that picks what goes to a file, and the system's
 * picker of a file to import. How things ended stands over the rows, each in a band of its own: an
 * import that has not ended, then what went out, then what came in, the newest first in each. What
 * is under way follows them.
 */
@Composable
internal fun TransferPage(
    nav: SettingsNav,
    transfer: SettingsTransfer,
    state: TransferState,
) {
    val importer =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) transfer.read(uri) else transfer.pickerClosed()
        }
    // The answer comes before the page is in front again. Without one the picker is gone all the same.
    LifecycleResumeEffect(transfer) {
        transfer.pickerClosed()
        onPauseOrDispose {}
    }
    val reading = isLate(state.reading)
    val saving = isLate(state.saving.firstOrNull())
    PageFrame(stringResource(R.string.settings_transfer), onBack = nav::up) {
        RowList {
            state.unfinished?.let { item { UnfinishedBand(it, transfer::tryAgain) } }
            for (result in state.exports + state.imports) {
                item {
                    key(result.id) {
                        ResultBand(
                            result.outcome,
                            onClose = { transfer.close(result.id) },
                            modifier = Modifier.seenOnScreen { transfer.seen(result.id) },
                        )
                    }
                }
            }
            if (reading) {
                item {
                    ProgressRow(
                        stringResource(R.string.transfer_reading),
                        cancel = { FrameButton(stringResource(R.string.btn_cancel), transfer::cancelReading) },
                    )
                }
            }
            if (saving) item { ProgressRow(stringResource(R.string.transfer_saving)) }
            item { GroupHeading(stringResource(R.string.transfer_file_heading)) }
            item {
                ListRow(
                    stringResource(R.string.transfer_export),
                    detail = stringResource(R.string.transfer_export_detail),
                    chevron = true,
                ) {
                    // It starts with everything picked, whatever an earlier one was left with.
                    transfer.closeExport()
                    nav.open(SettingsPage.Export)
                }
            }
            item {
                ListRow(
                    stringResource(R.string.transfer_import),
                    detail = stringResource(R.string.transfer_import_detail),
                ) {
                    if (transfer.askForImport()) importer.launch(arrayOf("*/*"))
                }
            }
        }
    }
}

/**
 * Calls [onSeen] once a line of the band this is on is in view while the app is in front: neither
 * another app's window nor one of the system over it counts as seen, nor does a band of which only
 * the room over its words shows. Beside another app that has the input it is in front all the same.
 */
@Composable
private fun Modifier.seenOnScreen(onSeen: () -> Unit): Modifier {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val uncovered = LocalWindowInfo.current.isWindowFocused || LocalBesideAnotherApp.current
    val front = lifecycle.isAtLeast(Lifecycle.State.RESUMED) && uncovered
    val line = with(LocalDensity.current) { (T.spaceMd + lineHeight(T.fontSizeBody)).toPx().roundToInt() }
    var shown by remember { mutableIntStateOf(0) }
    val inView = shown >= line
    LaunchedEffect(front, inView) { if (front && inView) onSeen() }
    return onGloballyPositioned { shown = it.boundsInWindow().height.roundToInt() }
}

/** The import the disk let end neither way. It is a condition, so it cannot be closed. */
@Composable
private fun UnfinishedBand(
    unfinished: UnfinishedImport,
    onTryAgain: () -> Unit,
) = Band(
    tone = FeedbackTone.Warning,
    title = stringResource(R.string.transfer_unfinished_title),
    text = stringResource(R.string.transfer_unfinished_body),
    actions = {
        FrameButton(stringResource(R.string.btn_try_again), onTryAgain, enabled = unfinished.trying == null)
    },
    busy = isLate(unfinished.trying),
)

@Composable
private fun ResultBand(
    outcome: TransferOutcome,
    onClose: () -> Unit,
    modifier: Modifier,
) {
    when (outcome) {
        is TransferOutcome.Exported -> {
            ExportedBand(outcome, onClose, modifier)
        }

        is TransferOutcome.ExportFailed -> {
            NotSavedBand(
                stringResource(R.string.transfer_export_partial),
                outcome.name,
                outcome.detail,
                onClose,
                modifier,
            )
        }

        is TransferOutcome.Imported -> {
            val imported = stringResource(R.string.transfer_imported)
            val earlier = stringResource(R.string.transfer_earlier_cancelled).takeIf { outcome.earlierCancelled }
            Band(
                modifier,
                FeedbackTone.Success,
                title = imported.takeIf { earlier != null },
                text = earlier ?: imported,
                onClose = onClose,
            )
        }

        is TransferOutcome.NotRead -> {
            Band(
                modifier,
                FeedbackTone.Error,
                title = stringResource(R.string.transfer_import_failed, outcome.name),
                text = words(outcome.problem),
                onClose = onClose,
            )
        }

        is TransferOutcome.ImportFailed -> {
            val why =
                when (outcome.why) {
                    ImportFailure.Cancelled -> R.string.transfer_failed_body
                    ImportFailure.NotStarted -> R.string.transfer_earlier_first
                    ImportFailure.SettingsChanged -> R.string.transfer_changed
                }
            ImportFailedBand(stringResource(why), outcome.earlierCancelled, onClose, modifier, outcome.name)
        }

        TransferOutcome.EarlierCancelled -> {
            EarlierCancelledBand(onClose, modifier)
        }
    }
}

/** What was saved, and how it differs from what the device has. */
@Composable
private fun ExportedBand(
    outcome: TransferOutcome.Exported,
    onClose: () -> Unit,
    modifier: Modifier,
) {
    val saved = stringResource(R.string.transfer_exported, outcome.name)
    val left = outcome.left
    if (left == LeftOut.NONE) {
        Band(modifier, FeedbackTone.Success, text = saved, onClose = onClose)
        return
    }
    val refused = sectionList(left.refused)
    val repaired = sectionList(left.repaired)
    Band(
        modifier,
        if (left.loses) FeedbackTone.Warning else FeedbackTone.Info,
        title = saved,
        text =
            sentences(
                if (left.refused.isEmpty()) null else stringResource(R.string.transfer_out_parts, refused),
                if (left.icons == 0) {
                    null
                } else {
                    pluralStringResource(R.plurals.transfer_out_icons, left.icons, left.icons)
                },
                if (left.repaired.isEmpty()) null else stringResource(R.string.transfer_out_changed, repaired),
            ),
        onClose = onClose,
    )
}

/** The file [name] was not saved, or not all of it. [detail] is what the system or the library said. */
@Composable
internal fun NotSavedBand(
    text: String,
    name: String,
    detail: String?,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) = Band(
    modifier,
    FeedbackTone.Error,
    title = stringResource(R.string.transfer_export_failed, name),
    text = text,
    detail = detail?.takeIf { it.isNotBlank() }?.let { { RemoteText(stringResource(R.string.text_details), it) } },
    onClose = onClose,
)

/** An import that changed nothing. [name] is its file, where nothing else on the page says which one it was. */
@Composable
internal fun ImportFailedBand(
    text: String,
    earlierCancelled: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    name: String? = null,
) {
    val earlier = stringResource(R.string.transfer_earlier_cancelled).takeIf { earlierCancelled }
    Band(
        modifier,
        FeedbackTone.Error,
        title = stringResource(R.string.transfer_failed_title),
        text = sentences(text, earlier),
        detail = name?.let { { Reason(it) } },
        onClose = onClose,
    )
}

@Composable
internal fun EarlierCancelledBand(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) = Band(modifier, FeedbackTone.Info, text = stringResource(R.string.transfer_earlier_cancelled), onClose = onClose)

@Composable
private fun words(problem: ReadProblem): String =
    when (problem) {
        ReadProblem.TooLarge -> {
            stringResource(R.string.transfer_file_over, shortSize(limits().documentBytes.toLong()))
        }

        ReadProblem.NotSettings -> {
            stringResource(R.string.transfer_not_settings)
        }

        ReadProblem.Newer -> {
            stringResource(R.string.transfer_newer)
        }

        ReadProblem.Damaged -> {
            stringResource(R.string.transfer_file_damaged)
        }

        ReadProblem.Unreadable -> {
            stringResource(R.string.transfer_unreadable)
        }
    }
