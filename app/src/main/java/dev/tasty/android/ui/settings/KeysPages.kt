package dev.tasty.android.ui.settings

import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tasty.android.settings.ActionGroup
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.Keybindings
import dev.tasty.android.settings.Preset
import dev.tasty.android.settings.Recording
import dev.tasty.android.ui.ListPopup
import dev.tasty.android.ui.PageBandView
import dev.tasty.android.ui.PopupAction
import dev.tasty.android.ui.PopupButtons
import dev.tasty.android.ui.PopupFrame
import dev.tasty.android.ui.PopupItem
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.parts.Band
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.FormBar
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.KeyChip
import dev.tasty.android.ui.parts.KeyChips
import dev.tasty.android.ui.parts.LineKind
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.Reason
import dev.tasty.android.ui.parts.ReasonTone
import dev.tasty.android.ui.parts.RecordField
import dev.tasty.android.ui.parts.Replace
import dev.tasty.android.ui.parts.RowButton
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.RowValue
import dev.tasty.android.ui.parts.lineStyle
import dev.tasty.android.ui.remote.PopupActions
import dev.tasty.android.ui.remote.PopupBody
import dev.tasty.android.workspace.LocalAppKeys
import io.github.tasty_terminal.tasty.R
import dev.tasty.android.ui.TastyTokens as T

/**
 * The Keybindings pages: the groups and the preset, a group's actions, an action's keys, and a
 * preset's comparison. Every edit goes to one draft ([AppSettings.keyDraft]); the saved keys keep
 * working until Save. While the draft differs from them, a bar at the bottom of every page counts
 * the changed actions and has Discard and Save. Back from the first page with changes asks first.
 */
@Composable
internal fun KeysPages(
    page: SettingsPage,
    nav: SettingsNav,
) {
    val settings = AppSettings.of(LocalContext.current)
    val saved by settings.keys.collectAsStateWithLifecycle()
    val draft by settings.keyDraft.collectAsStateWithLifecycle()
    val shown = draft ?: saved
    val keys =
        KeysState(shown, saved) { next ->
            settings.keyDraft.value = next.takeUnless { it == saved }
        }
    var discarding by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    val save = {
        settings.saveKeys(shown)
        settings.keyDraft.value = null
    }
    val savedWords = stringResource(R.string.keybind_saved)
    val saveHere = {
        save()
        nav.band(page, PageBand(FeedbackTone.Success, savedWords))
    }
    val bar: (@Composable () -> Unit)? =
        if (keys.changes == 0 || page is SettingsPage.KeysPreset) {
            null
        } else {
            { DraftBar(keys.changes, onDiscard = { discarding = true }, onSave = saveHere) }
        }
    val keyboard = rememberKeyboardConnected()
    Box(Modifier.fillMaxSize()) {
        when (page) {
            SettingsPage.Keys -> {
                KeysRoot(nav, keys, keyboard, bar) { if (keys.changes == 0) nav.up() else leaving = true }
            }

            is SettingsPage.KeysGroup -> {
                GroupPage(page, nav, keys, keyboard, bar)
            }

            is SettingsPage.KeysAction -> {
                ActionPage(page, nav, keys, keyboard, bar)
            }

            is SettingsPage.KeysPreset -> {
                PresetPage(page.preset, nav, keys)
            }

            SettingsPage.Root, SettingsPage.Layouts, SettingsPage.SpareLayouts,
            is SettingsPage.Layout, is SettingsPage.LayoutBay,
            SettingsPage.General, SettingsPage.Accessibility, SettingsPage.Buttons,
            is SettingsPage.Entry, is SettingsPage.Menu, is SettingsPage.Icon, SettingsPage.Transfer,
            SettingsPage.Export,
            SettingsPage.Import,
            is SettingsPage.ImportChanges,
            SettingsPage.ImportUnused,
            SettingsPage.Pad,
            is SettingsPage.PadCell,
            is SettingsPage.PadKeyPick,
            is SettingsPage.PadIcon,
            -> {}
        }
        if (discarding) {
            UnsavedPopup(
                title = stringResource(R.string.keybind_discard_title),
                count = keys.changes,
                onDismiss = { discarding = false },
                stringResource(R.string.btn_cancel) to { discarding = false },
                stringResource(R.string.btn_discard) to {
                    discarding = false
                    settings.keyDraft.value = null
                },
            )
        }
        if (leaving) {
            UnsavedPopup(
                title = stringResource(R.string.keybind_leave_title),
                count = keys.changes,
                onDismiss = { leaving = false },
                stringResource(R.string.btn_discard) to {
                    leaving = false
                    settings.keyDraft.value = null
                    nav.up()
                },
                stringResource(R.string.btn_cancel) to { leaving = false },
                stringResource(R.string.btn_save) to {
                    leaving = false
                    save()
                    nav.up()
                },
            )
        }
    }
}

/** The keys the pages show ([shown], the draft or the saved keys), the saved keys, and how to change the draft. */
internal class KeysState(
    val shown: Keybindings,
    val saved: Keybindings,
    val edit: (Keybindings) -> Unit,
) {
    /** How many actions' keys differ from the saved ones. */
    val changes: Int get() = shown.changedFrom(saved).size
}

/** The bar of a draft: how many actions changed, then Discard and Save. */
@Composable
private fun DraftBar(
    changes: Int,
    onDiscard: () -> Unit,
    onSave: () -> Unit,
) {
    FormBar {
        Text(
            pluralStringResource(R.plurals.keybind_unsaved, changes, changes),
            modifier = Modifier.weight(1f).align(Alignment.CenterVertically).padding(horizontal = T.spaceSm),
            color = T.textSecondary,
            fontSize = T.fontSizeBody,
        )
        FrameButton(stringResource(R.string.btn_discard), onDiscard)
        FrameButton(stringResource(R.string.btn_save), onSave, primary = true)
    }
}

/** The band over every Keybindings page while no hardware keyboard is connected. */
private fun LazyListScope.noKeyboardBand(keyboard: Boolean) {
    if (!keyboard) {
        item { Band(tone = FeedbackTone.Info, text = stringResource(R.string.keybind_no_keyboard)) }
    }
}

@Composable
private fun KeysRoot(
    nav: SettingsNav,
    keys: KeysState,
    keyboard: Boolean,
    bar: (@Composable () -> Unit)?,
    onBack: () -> Unit,
) {
    var picking by remember { mutableStateOf(false) }
    val preset = keys.shown.preset()
    Box(Modifier.fillMaxSize()) {
        PageFrame(stringResource(R.string.settings_keys), onBack = onBack, bar = bar) {
            RowList {
                noKeyboardBand(keyboard)
                item { PageBandView(nav, SettingsPage.Keys) }
                item { GroupHeading(stringResource(R.string.keybind_actions_heading)) }
                for (group in KEY_GROUPS) {
                    item {
                        ListRow(stringResource(group.label), chevron = true) { nav.open(SettingsPage.KeysGroup(group)) }
                    }
                }
                item { GroupHeading(stringResource(R.string.keybind_all_heading), rule = true) }
                item {
                    ListRow(
                        stringResource(R.string.keybind_preset),
                        end = {
                            RowValue(
                                preset?.label ?: stringResource(R.string.keybind_preset_custom),
                            )
                        },
                        held = picking,
                    ) { picking = true }
                }
            }
        }
        if (picking) {
            ListPopup(
                title = stringResource(R.string.keybind_preset),
                items =
                    Preset.entries.map { p ->
                        PopupItem.Action(p.label, current = p == preset) { nav.open(SettingsPage.KeysPreset(p)) }
                    },
                onDismiss = { picking = false },
            )
        }
    }
}

@Composable
private fun GroupPage(
    page: SettingsPage.KeysGroup,
    nav: SettingsNav,
    keys: KeysState,
    keyboard: Boolean,
    bar: (@Composable () -> Unit)?,
) {
    val none = stringResource(R.string.compare_none)
    PageFrame(stringResource(page.group.label), onBack = nav::up, bar = bar) {
        RowList {
            noKeyboardBand(keyboard)
            item { PageBandView(nav, page) }
            for (action in AppAction.BINDABLE.filter { it.group == page.group }) {
                item {
                    ListRow(
                        stringResource(action.label),
                        end = { KeyChips(keys.shown[action], none) { more(it) } },
                        chevron = true,
                    ) { nav.open(SettingsPage.KeysAction(action)) }
                }
            }
        }
    }
}

@Composable
private fun more(count: Int): String = stringResource(R.string.keybind_more, count)

/**
 * One action's keys: a row per key with a remove button, then Add key, which opens the recording
 * popup. A key another action has asks before it moves here.
 */
@Composable
private fun ActionPage(
    page: SettingsPage.KeysAction,
    nav: SettingsNav,
    keys: KeysState,
    keyboard: Boolean,
    bar: (@Composable () -> Unit)?,
) {
    val action = page.action
    val chords = keys.shown[action]
    var recording by remember { mutableStateOf(false) }
    var conflict by remember { mutableStateOf<Pair<KeyChord, AppAction>?>(null) }
    val name = stringResource(action.label)
    Box(Modifier.fillMaxSize()) {
        PageFrame(name, onBack = nav::up, sub = stringResource(action.group.label), bar = bar) {
            RowList {
                noKeyboardBand(keyboard)
                item { PageBandView(nav, page) }
                for (chord in chords) {
                    item {
                        KeyRow(chord) { keys.edit(keys.shown.with(action, keys.shown[action] - chord)) }
                    }
                }
                item {
                    ListRow(
                        stringResource(R.string.keybind_add),
                        icon = TastyIcons.plus,
                        enabled = keyboard,
                        reason = stringResource(R.string.keybind_add_no_keyboard),
                        rule = chords.isNotEmpty(),
                        held = recording || conflict != null,
                    ) { recording = true }
                }
            }
        }
        if (recording) {
            RecordPopup(name, keyboard, onDismiss = { recording = false }) { chord ->
                recording = false
                val owner = keys.shown.actionOf(chord)
                when {
                    owner == action -> {}

                    owner == null -> {
                        keys.edit(keys.shown.with(action, keys.shown[action] + chord))
                    }

                    else -> {
                        conflict = chord to owner
                    }
                }
            }
        }
        conflict?.let { (chord, owner) ->
            PopupFrame(stringResource(R.string.keybind_conflict_title), { conflict = null }) {
                PopupBody {
                    Text(
                        stringResource(R.string.keybind_conflict_body, chord.label, stringResource(owner.label), name),
                        color = T.textPrimary,
                        fontSize = T.androidPopupFontSize,
                    )
                }
                PopupActions(
                    stringResource(R.string.btn_cancel) to { conflict = null },
                    stringResource(R.string.keybind_conflict_ok) to {
                        conflict = null
                        keys.edit(keys.shown.reassigned(chord, action))
                    },
                )
            }
        }
    }
}

/** A key of an action: its chip, and a button that removes it from the draft at once. */
@Composable
private fun KeyRow(
    chord: KeyChord,
    onRemove: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(T.androidPopupRowHeight).padding(start = T.androidPopupPaddingX),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) { KeyChip(chord.label) }
        RowButton(TastyIcons.trash, stringResource(R.string.keybind_remove), onRemove)
    }
}

/**
 * The recording popup: every key of the keyboard goes to its field while it is open. Held
 * modifiers show as a chip; a key that ends a combination gives it to [onTaken]. A typing key
 * without Ctrl, Alt or Meta is refused and the field keeps waiting. Cancel, back and Esc close it.
 */
@Composable
private fun RecordPopup(
    title: String,
    keyboard: Boolean,
    onDismiss: () -> Unit,
    onTaken: (KeyChord) -> Unit,
) {
    val appKeys = LocalAppKeys.current
    var held by remember { mutableStateOf<String?>(null) }
    var plain by remember { mutableStateOf(false) }
    DisposableEffect(appKeys) {
        appKeys.recorder = { event ->
            when (val result = Recording.of(event.keyCode, event.metaState, event.action == KeyEvent.ACTION_DOWN)) {
                Recording.Waiting -> {
                    held = null
                }

                is Recording.Held -> {
                    held = result.label
                    plain = false
                }

                Recording.Plain -> {
                    held = null
                    plain = true
                }

                Recording.Cancel -> {
                    onDismiss()
                }

                is Recording.Taken -> {
                    onTaken(result.chord)
                }
            }
        }
        onDispose { appKeys.recorder = null }
    }
    PopupFrame(title, onDismiss) {
        Column(
            Modifier.padding(
                start = T.androidPopupPaddingX,
                end = T.androidPopupPaddingX,
                top = T.androidPopupPaddingX,
            ),
        ) {
            RecordField(stringResource(R.string.keybind_record_hint), held.takeIf { keyboard }, lost = !keyboard)
            val (reason, tone) =
                when {
                    !keyboard -> R.string.keybind_record_lost to ReasonTone.Warning
                    plain -> R.string.keybind_record_plain to ReasonTone.Error
                    else -> R.string.keybind_record_cancel_hint to ReasonTone.Muted
                }
            Reason(stringResource(reason), Modifier.padding(top = T.spaceXs), tone)
        }
        PopupButtons(listOf(PopupAction(stringResource(R.string.btn_cancel), primary = false, onClick = onDismiss)))
    }
}

/** Asks about the changes not saved: [title], how many, and [buttons], the main one last. */
@Composable
private fun UnsavedPopup(
    title: String,
    count: Int,
    onDismiss: () -> Unit,
    vararg buttons: Pair<String, () -> Unit>,
) {
    PopupFrame(title, onDismiss) {
        PopupBody {
            Text(
                pluralStringResource(R.plurals.keybind_unsaved_body, count, count),
                color = T.textPrimary,
                fontSize = T.androidPopupFontSize,
            )
        }
        PopupActions(*buttons)
    }
}

/**
 * A preset's comparison with the draft: how many actions change, then by group the actions whose
 * keys change, what they have now and what they get. Apply puts the preset in the draft.
 */
@Composable
private fun PresetPage(
    preset: Preset,
    nav: SettingsNav,
    keys: KeysState,
) {
    val next = preset.keys
    val changed = next.changedFrom(keys.shown)
    val drafted = stringResource(R.string.keybind_preset_drafted, preset.label)
    PageFrame(
        stringResource(R.string.keybind_preset_title, preset.label),
        onBack = nav::up,
        bar = {
            FormBar {
                FrameButton(stringResource(R.string.btn_cancel), nav::up)
                FrameButton(stringResource(R.string.btn_apply), {
                    keys.edit(next)
                    nav.up()
                    nav.band(SettingsPage.Keys, PageBand(FeedbackTone.Info, drafted))
                }, primary = true, enabled = changed.isNotEmpty())
            }
        },
    ) {
        if (changed.isEmpty()) {
            Replace(
                stringResource(R.string.keybind_preset_same_title),
                Modifier.fillMaxSize(),
                tone = FeedbackTone.Empty,
                glyph = TastyIcons.keyboard,
            )
        } else {
            RowList {
                item {
                    SummaryText(pluralStringResource(R.plurals.keybind_preview_summary, changed.size, changed.size))
                }
                keyChanges(changed, keys.shown, next)
            }
        }
    }
}

/** The rows of the actions in [changed] by group: what they have [now] and, at the end, what they get ([next]). */
internal fun LazyListScope.keyChanges(
    changed: List<AppAction>,
    now: Keybindings,
    next: Keybindings,
    firstRule: Boolean = false,
) {
    var first = !firstRule
    for (group in KEY_GROUPS) {
        val rows = changed.filter { it.group == group }
        if (rows.isEmpty()) continue
        val rule = !first
        first = false
        item { GroupHeading(stringResource(group.label), rule = rule) }
        for (action in rows) {
            item {
                val none = stringResource(R.string.compare_none)
                val was = now[action].joinToString(", ") { it.label }
                ListRow(
                    stringResource(action.label),
                    detail = stringResource(R.string.compare_now, was.ifEmpty { none }),
                    detailKind = if (was.isEmpty()) LineKind.Plain else LineKind.Mono,
                    end = { KeyChips(next[action], none) { more(it) } },
                )
            }
        }
    }
}

/** A text block over the rows of a comparison: body size, secondary ink. */
@Composable
internal fun SummaryText(text: String) {
    Text(
        text,
        modifier = Modifier.fillMaxWidth().padding(horizontal = T.androidPopupPaddingX, vertical = T.spaceMd),
        style = lineStyle(T.fontSizeBody, T.textSecondary),
    )
}

/** The groups of actions that take keys, in the desktop's order, with the bays last. */
internal val KEY_GROUPS =
    listOf(ActionGroup.Workspace, ActionGroup.Pane, ActionGroup.Tab, ActionGroup.Surface, ActionGroup.Bays)
