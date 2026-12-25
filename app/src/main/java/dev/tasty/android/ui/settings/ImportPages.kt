package dev.tasty.android.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.transfer.HeldImport
import dev.tasty.android.settings.transfer.ImportItem
import dev.tasty.android.settings.transfer.ImportNote
import dev.tasty.android.settings.transfer.KeyChange
import dev.tasty.android.settings.transfer.SectionChanges
import dev.tasty.android.settings.transfer.SettingsTransfer
import dev.tasty.android.settings.transfer.UnreadReason
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.languageLabel
import dev.tasty.android.ui.parts.Band
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.FormBar
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.KeyChips
import dev.tasty.android.ui.parts.LineKind
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.Mark
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.ProgressBlock
import dev.tasty.android.ui.parts.Reason
import dev.tasty.android.ui.parts.ReasonTone
import dev.tasty.android.ui.parts.RowButton
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.RowNote
import dev.tasty.android.ui.parts.RowValue
import dev.tasty.android.ui.parts.lineStyle
import io.github.tasty_terminal.tasty.R
import uniffi.tasty_account.Platform
import uniffi.tasty_account.SectionProvenance
import uniffi.tasty_account.limits
import dev.tasty.android.ui.TastyTokens as T

/** The pages of the import in [held]: what the file has, what one part changes, and the parts not used here. */
@Composable
internal fun ImportPages(
    page: SettingsPage,
    nav: SettingsNav,
    transfer: SettingsTransfer,
    held: HeldImport,
) {
    // Kept while a page of the import is over the list.
    val list = rememberSaveable(held.id, saver = LazyListState.Saver) { LazyListState() }
    val answers = rememberSaveable(held.id) { mutableIntStateOf(held.answers) }
    if (page is SettingsPage.ImportChanges) {
        ChangesPage(page.section, nav, held)
    } else if (page == SettingsPage.ImportUnused) {
        UnusedPage(nav, held)
    } else {
        ImportPage(nav, transfer, held, list, answers)
    }
}

/**
 * What a file has: a check row for each part that can be imported, with how much it changes and
 * where it comes from, then the parts that cannot be read, each with its reason, and the way to the
 * parts only other platforms use. Apply applies the picked parts together; Cancel and back change
 * nothing. While they are applied the page cannot be left.
 */
@Composable
private fun ImportPage(
    nav: SettingsNav,
    transfer: SettingsTransfer,
    held: HeldImport,
    list: LazyListState,
    /** The answers to Apply the list has gone to its top for. */
    answers: MutableIntState,
) {
    val applying = held.applying != null
    val leave = { if (!applying) nav.up() }
    val title = stringResource(R.string.transfer_preview_title)
    if (isLate(held.applying)) {
        PageFrame(title, onBack = leave, sub = held.name) {
            ProgressBlock(stringResource(R.string.transfer_applying))
        }
        return
    }
    // What the last tap on Apply came to is at the top: a band, or that nothing would change any more.
    LaunchedEffect(held.answers) {
        if (held.answers != answers.intValue) {
            list.scrollToItem(0)
            answers.intValue = held.answers
        }
    }
    PageFrame(
        title,
        onBack = leave,
        sub = held.name,
        bar = {
            FormBar {
                FrameButton(stringResource(R.string.btn_cancel), leave)
                FrameButton(
                    stringResource(R.string.btn_apply),
                    transfer::apply,
                    primary = true,
                    enabled = !applying && held.changes && held.chosen.isNotEmpty(),
                )
            }
        },
    ) {
        RowList(state = list) {
            held.note?.let { item { NoteBand(it, transfer::closeNote) } }
            item {
                when {
                    held.items.isEmpty() -> {
                        TitledText(
                            stringResource(R.string.transfer_none_title),
                            stringResource(R.string.transfer_none_body),
                        )
                    }

                    !held.changes -> {
                        TitledText(
                            stringResource(R.string.transfer_same_title),
                            stringResource(R.string.transfer_same_body),
                        )
                    }

                    else -> {
                        SummaryText(stringResource(R.string.transfer_preview_summary))
                    }
                }
            }
            if (held.items.isNotEmpty()) {
                item { GroupHeading(stringResource(R.string.transfer_can_heading), rule = true) }
                for (item in held.items) importable(item, held, nav, transfer)
            }
            if (held.unread.isNotEmpty()) {
                item { GroupHeading(stringResource(R.string.transfer_unread_heading), rule = true) }
                for (section in held.unread) {
                    item {
                        val name = sectionName(section.name)
                        ListRow(
                            name ?: section.name,
                            nameKind = if (name == null) LineKind.Mono else LineKind.Plain,
                            checked = false,
                            enabled = false,
                            reason = words(section.reason),
                        )
                    }
                }
            }
            if (held.unused.isNotEmpty()) {
                item {
                    ListRow(
                        stringResource(R.string.transfer_unused),
                        end = { RowValue("${held.unused.size}") },
                        chevron = true,
                        rule = true,
                    ) { nav.open(SettingsPage.ImportUnused) }
                }
            }
        }
    }
}

/** A heading and a text at the top of the page, in place of what it says when something changes. */
@Composable
private fun TitledText(
    title: String,
    text: String,
) = Text(
    buildAnnotatedString {
        withStyle(SpanStyle(T.textPrimary, fontWeight = T.fontWeightSemibold)) { append(title) }
        append("\n")
        append(text)
    },
    modifier = Modifier.fillMaxWidth().padding(horizontal = T.androidPopupPaddingX, vertical = T.spaceMd),
    style = lineStyle(T.fontSizeBody, T.textSecondary),
)

@Composable
private fun NoteBand(
    note: ImportNote,
    onClose: () -> Unit,
) {
    when (note) {
        is ImportNote.Failed -> {
            ImportFailedBand(stringResource(R.string.transfer_failed_body), note.earlierCancelled, onClose)
        }

        ImportNote.EarlierPending -> {
            ImportFailedBand(stringResource(R.string.transfer_earlier), earlierCancelled = false, onClose)
        }

        is ImportNote.Updated -> {
            // It goes with the next tap on Apply.
            val earlier = stringResource(R.string.transfer_earlier_cancelled).takeIf { note.earlierCancelled }
            Band(
                tone = FeedbackTone.Warning,
                title = stringResource(R.string.transfer_updated_title),
                text = sentences(stringResource(R.string.transfer_updated_body, sectionList(note.changed)), earlier),
            )
        }

        ImportNote.EarlierCancelled -> {
            EarlierCancelledBand(onClose)
        }
    }
}

/** The row of a part that can be imported, with what a tap on Apply does beside its changes. */
private fun LazyListScope.importable(
    item: ImportItem,
    held: HeldImport,
    nav: SettingsNav,
    transfer: SettingsTransfer,
) {
    val section = item.section
    val origin = held.origins[section]
    item {
        val name = sectionName(section)
        val show = stringResource(R.string.transfer_show, name)
        ListRow(
            name,
            checked = section in held.chosen,
            nameEnd = { Mark(amount(item)) },
            detail = origin?.let(::originLine),
            button =
                if (item.count == 0) {
                    null
                } else {
                    { RowButton(TastyIcons.chevronRight, show, { nav.open(SettingsPage.ImportChanges(section)) }) }
                },
        ) { transfer.toggleImport(section) }
    }
    if (hasNotes(item)) {
        item {
            RowNote(lead = true) { Notes(item, origin) }
        }
    }
}

@Composable
private fun amount(item: ImportItem): String =
    if (item.section == ExportedSection.Layouts) {
        if (item.count == 0) {
            stringResource(R.string.transfer_add_none)
        } else {
            stringResource(R.string.transfer_add, item.count)
        }
    } else if (item.count == 0) {
        stringResource(R.string.transfer_no_change)
    } else {
        pluralStringResource(R.plurals.transfer_changes, item.count, item.count)
    }

/** Whether [item] gives a setting its default, leaves out default keys or drops a value. */
private fun loses(item: ImportItem): Boolean = item.reset > 0 || item.defaultTaken > 0 || item.dropped > 0

/** The platform [item] was saved on when that is another one and something is lost with it. */
private fun foreign(
    item: ImportItem,
    origin: SectionProvenance?,
): Platform? = origin?.platform?.takeIf { it != Platform.ANDROID && loses(item) }

private fun hasNotes(item: ImportItem): Boolean {
    val own =
        when (val changes = item.changes) {
            is SectionChanges.Language -> changes.unknown != null
            is SectionChanges.Layouts -> changes.added.isNotEmpty() || changes.skipped > 0
            is SectionChanges.Keys -> item.draft
            is SectionChanges.Buttons, is SectionChanges.Pad -> false
        }
    return own || loses(item)
}

@Composable
private fun Notes(
    item: ImportItem,
    origin: SectionProvenance?,
) {
    if (loses(item)) {
        val saved = foreign(item, origin)?.let { stringResource(R.string.transfer_other_platform, platformName(it)) }
        val reset =
            if (item.reset == 0) {
                null
            } else {
                pluralStringResource(R.plurals.transfer_reset_here, item.reset, item.reset)
            }
        val taken =
            if (item.defaultTaken == 0) {
                null
            } else {
                pluralStringResource(R.plurals.transfer_default_taken, item.defaultTaken, item.defaultTaken)
            }
        val dropped =
            if (item.dropped == 0) {
                null
            } else {
                pluralStringResource(R.plurals.transfer_left_out, item.dropped, item.dropped)
            }
        Reason(sentences(saved, reset, taken, dropped), tone = ReasonTone.Warning)
    }
    when (val changes = item.changes) {
        is SectionChanges.Language -> {
            changes.unknown?.let {
                Reason(stringResource(R.string.transfer_language_unknown, it), tone = ReasonTone.Warning)
            }
        }

        is SectionChanges.Layouts -> {
            val added = stringResource(R.string.transfer_add_note).takeIf { changes.added.isNotEmpty() }
            val same =
                if (changes.skipped == 0) {
                    null
                } else {
                    pluralStringResource(R.plurals.transfer_add_same, changes.skipped, changes.skipped)
                }
            if (added != null || same != null) Reason(sentences(added, same))
        }

        is SectionChanges.Keys -> {
            if (item.draft) Reason(stringResource(R.string.transfer_draft_import), tone = ReasonTone.Warning)
        }

        is SectionChanges.Buttons, is SectionChanges.Pad -> {}
    }
}

@Composable
private fun words(reason: UnreadReason): String =
    when (reason) {
        UnreadReason.Unknown -> {
            stringResource(R.string.transfer_unknown)
        }

        UnreadReason.Newer -> {
            stringResource(R.string.transfer_part_newer)
        }

        UnreadReason.IconTooLarge -> {
            stringResource(R.string.transfer_icon_over, shortSize(limits().svgBytes.toLong()))
        }

        UnreadReason.Invalid -> {
            stringResource(R.string.transfer_invalid)
        }
    }

/** What importing [section] changes: each setting by its name, what it is now, and what comes in at the end. */
@Composable
private fun ChangesPage(
    section: ExportedSection,
    nav: SettingsNav,
    held: HeldImport,
) {
    val changes = held.items.firstOrNull { it.section == section }?.changes
    PageFrame(sectionName(section), onBack = nav::up, sub = held.name) {
        RowList {
            when (changes) {
                is SectionChanges.Language -> {
                    item {
                        ListRow(
                            stringResource(R.string.settings_language),
                            detail = stringResource(R.string.compare_now, languageLabel(changes.now)),
                            end = { RowValue(languageLabel(changes.next)) },
                        )
                    }
                }

                is SectionChanges.Layouts -> {
                    for (layout in changes.added) {
                        item { ListRow(layout.name, icon = TastyIcons.plus, detail = baysOf(layout.setup)) }
                    }
                }

                is SectionChanges.Keys -> {
                    for (change in changes.changed) item { KeyRow(change) }
                }

                is SectionChanges.Buttons -> {
                    item { SummaryText(stringResource(R.string.transfer_replace_buttons)) }
                    item {
                        CountRow(R.string.a11y_buttons, R.plurals.count_buttons, changes.now.size, changes.next.size)
                    }
                }

                is SectionChanges.Pad -> {
                    item { SummaryText(stringResource(R.string.transfer_replace_pad)) }
                    item { CountRow(R.string.pad_layout, R.plurals.count_keys, changes.now.count, changes.next.count) }
                }

                null -> {}
            }
        }
    }
}

@Composable
private fun KeyRow(change: KeyChange) {
    val none = stringResource(R.string.compare_none)
    val now = change.now.joinToString(", ") { it.label }
    ListRow(
        stringResource(change.action.label),
        detail = stringResource(R.string.compare_now, now.ifEmpty { none }),
        detailKind = if (now.isEmpty()) LineKind.Plain else LineKind.Mono,
        end = { KeyChips(change.next, none) { stringResource(R.string.keybind_more, it) } },
    )
}

@Composable
private fun CountRow(
    name: Int,
    count: Int,
    now: Int,
    next: Int,
) = ListRow(
    stringResource(name),
    detail = stringResource(R.string.compare_now, pluralStringResource(count, now, now)),
    end = { RowValue(pluralStringResource(count, next, next)) },
)

/** The parts of the file that only other platforms use, each with where it comes from. */
@Composable
private fun UnusedPage(
    nav: SettingsNav,
    held: HeldImport,
) {
    PageFrame(stringResource(R.string.transfer_unused), onBack = nav::up, sub = held.name) {
        RowList {
            for (section in held.unused) {
                item {
                    val name = sectionName(section.name)
                    ListRow(
                        name ?: section.name,
                        nameKind = if (name == null) LineKind.Mono else LineKind.Plain,
                        detail = originLine(section.origin),
                    )
                }
            }
        }
    }
}
