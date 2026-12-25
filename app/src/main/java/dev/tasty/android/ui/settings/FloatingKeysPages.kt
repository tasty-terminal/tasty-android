package dev.tasty.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.IconRef
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.PadKey
import dev.tasty.android.ui.ListPopup
import dev.tasty.android.ui.PopupItem
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.parts.FormBar
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.KeyChip
import dev.tasty.android.ui.parts.KeyFace
import dev.tasty.android.ui.parts.KeyGlyph
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.PageKey
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.RowValue
import dev.tasty.android.ui.parts.hasKeyGlyph
import io.github.tasty_terminal.tasty.R
import dev.tasty.android.ui.TastyTokens as T

/**
 * The pages of the floating keys, under Settings › Accessibility: the size and the grid of keys, a
 * cell's page, the page that picks a key by touch, and its icons. Every change is kept at once.
 */
@Composable
internal fun FloatingKeysPages(
    page: SettingsPage,
    nav: SettingsNav,
) {
    val settings = AppSettings.of(LocalContext.current)
    val pad by settings.pad.collectAsStateWithLifecycle()
    when (page) {
        SettingsPage.Pad -> {
            PadPage(nav, pad, settings)
        }

        is SettingsPage.PadCell -> {
            CellPage(page, nav, pad, settings)
        }

        is SettingsPage.PadKeyPick -> {
            KeyPage(page, nav, pad, settings)
        }

        is SettingsPage.PadIcon -> {
            PadIconPage(page, nav, pad, settings)
        }

        SettingsPage.Root, SettingsPage.Layouts, SettingsPage.SpareLayouts,
        is SettingsPage.Layout, is SettingsPage.LayoutBay,
        SettingsPage.General, SettingsPage.Accessibility, SettingsPage.Keys,
        is SettingsPage.KeysGroup, is SettingsPage.KeysAction, is SettingsPage.KeysPreset, SettingsPage.Buttons,
        is SettingsPage.Entry, is SettingsPage.Menu, is SettingsPage.Icon, SettingsPage.Transfer,
        SettingsPage.Export,
        SettingsPage.Import,
        is SettingsPage.ImportChanges,
        SettingsPage.ImportUnused,
        -> {}
    }
}

/** What the Size and keys page has open. */
private sealed interface PadPopup {
    data object Rows : PadPopup

    data object Columns : PadPopup

    /** The question before a size that removes keys. */
    data class Shrink(
        val rows: Int,
        val cols: Int,
    ) : PadPopup

    data object Reset : PadPopup
}

@Composable
private fun PadPage(
    nav: SettingsNav,
    pad: FloatingKeys,
    settings: AppSettings,
) {
    var popup by remember { mutableStateOf<PadPopup?>(null) }
    val close = { popup = null }
    val resize = { rows: Int, cols: Int ->
        popup =
            if (pad.lostAt(rows, cols) > 0) {
                PadPopup.Shrink(rows, cols)
            } else {
                settings.updatePad { it.resized(rows, cols) }
                null
            }
    }
    Box(Modifier.fillMaxSize()) {
        PageFrame(stringResource(R.string.pad_layout), onBack = nav::up) {
            RowList {
                item {
                    ListRow(
                        stringResource(R.string.pad_rows),
                        end = { RowValue(pad.rows.toString()) },
                        held = popup == PadPopup.Rows,
                    ) { popup = PadPopup.Rows }
                }
                item {
                    ListRow(
                        stringResource(R.string.pad_columns),
                        end = { RowValue(pad.cols.toString()) },
                        held = popup == PadPopup.Columns,
                    ) { popup = PadPopup.Columns }
                }
                item { GroupHeading(stringResource(R.string.pad_keys_heading), rule = true) }
                item {
                    Text(
                        stringResource(R.string.pad_cell_hint),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = T.androidPopupPaddingX),
                        color = T.textSecondary,
                        fontSize = T.fontSizeBody,
                    )
                }
                item { PadCells(pad, nav, settings) }
                item {
                    ListRow(
                        stringResource(R.string.pad_reset),
                        rule = true,
                        enabled = !pad.isFirst,
                        reason = stringResource(R.string.pad_reset_same),
                        held = popup == PadPopup.Reset,
                    ) { popup = PadPopup.Reset }
                }
            }
        }
        when (val open = popup) {
            PadPopup.Rows -> {
                CountList(stringResource(R.string.pad_rows), FloatingKeys.MAX_ROWS, pad.rows, close) {
                    resize(it, pad.cols)
                }
            }

            PadPopup.Columns -> {
                CountList(stringResource(R.string.pad_columns), FloatingKeys.MAX_COLS, pad.cols, close) {
                    resize(pad.rows, it)
                }
            }

            is PadPopup.Shrink -> {
                val lost = pad.lostAt(open.rows, open.cols)
                Confirm(
                    title = stringResource(R.string.pad_shrink_title),
                    body = pluralStringResource(R.plurals.pad_shrink_body, lost, lost),
                    ok = stringResource(R.string.pad_shrink_ok),
                    onDismiss = close,
                ) { settings.updatePad { it.resized(open.rows, open.cols) } }
            }

            PadPopup.Reset -> {
                Confirm(
                    title = stringResource(R.string.pad_reset_title),
                    body = stringResource(R.string.pad_reset_body),
                    ok = stringResource(R.string.pad_reset_ok),
                    onDismiss = close,
                ) { settings.updatePad { FloatingKeys.FIRST } }
            }

            null -> {}
        }
    }
}

/** The list of the Rows or the Columns row: 1 to [most], the check on [current]. */
@Composable
private fun CountList(
    title: String,
    most: Int,
    current: Int,
    onDismiss: () -> Unit,
    onPick: (Int) -> Unit,
) {
    ListPopup(
        title = title,
        items = (1..most).map { PopupItem.Action(it.toString(), current = it == current) { onPick(it) } },
        onDismiss = onDismiss,
    )
}

/** The pad's cells at their real size: a key opens its cell's page, an empty cell the page that picks its key. */
@Composable
private fun PadCells(
    pad: FloatingKeys,
    nav: SettingsNav,
    settings: AppSettings,
) {
    val easy by settings.easy.collectAsStateWithLifecycle()
    Column(
        Modifier.fillMaxWidth().padding(vertical = T.spaceMd),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(T.androidPadGap),
    ) {
        for (row in 0 until pad.rows) {
            Row(horizontalArrangement = Arrangement.spacedBy(T.androidPadGap)) {
                for (col in 0 until pad.cols) {
                    val key = pad.at(row, col)
                    val place = stringResource(R.string.pad_cell_title, row + 1, col + 1)
                    val holds = key?.chord?.label ?: stringResource(R.string.pad_cell_empty)
                    PageKey(
                        label = "$place, $holds",
                        onClick = {
                            nav.open(
                                if (key == null) SettingsPage.PadKeyPick(row, col) else SettingsPage.PadCell(row, col),
                            )
                        },
                        modifier = Modifier.width(T.androidPadKeySize),
                        empty = key == null,
                    ) { if (key != null) KeyFace(key, easy.icons) }
                }
            }
        }
    }
}

/** The page of a cell that holds a key: the key, its icon, Move, and Clear cell last. */
@Composable
private fun CellPage(
    page: SettingsPage.PadCell,
    nav: SettingsNav,
    pad: FloatingKeys,
    settings: AppSettings,
) {
    val key = pad.at(page.row, page.col) ?: return Gone(nav)
    val easy by settings.easy.collectAsStateWithLifecycle()
    val keys by settings.keys.collectAsStateWithLifecycle()
    val runs = keys.actionOf(key.chord)
    var moving by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        PageFrame(stringResource(R.string.pad_cell_title, page.row + 1, page.col + 1), onBack = nav::up) {
            RowList {
                item {
                    ListRow(
                        stringResource(R.string.pad_key),
                        detail = runs?.let { stringResource(R.string.qa_detail_run, stringResource(it.label)) },
                        end = { KeyChip(key.chord.label) },
                        chevron = true,
                    ) { nav.open(SettingsPage.PadKeyPick(page.row, page.col)) }
                }
                item {
                    ListRow(
                        stringResource(R.string.qa_icon),
                        end = { KeyFace(key, easy.icons, T.iconButtonFg) },
                        chevron = true,
                    ) { nav.open(SettingsPage.PadIcon(page.row, page.col)) }
                }
                item { ListRow(stringResource(R.string.pad_move), held = moving) { moving = true } }
                item {
                    ListRow(stringResource(R.string.pad_clear), rule = true) {
                        nav.up()
                        settings.updatePad { it.with(page.row, page.col, null) }
                    }
                }
            }
        }
        if (moving) {
            val to = { label: Int, down: Int, right: Int ->
                Triple(label, page.row + down, page.col + right)
            }
            ListPopup(
                title = stringResource(R.string.pad_move),
                sub = stringResource(R.string.pad_move_sub),
                items =
                    listOf(
                        to(R.string.qa_move_up, -1, 0),
                        to(R.string.qa_move_down, 1, 0),
                        to(R.string.pad_move_left, 0, -1),
                        to(R.string.pad_move_right, 0, 1),
                    ).map { (label, row, col) ->
                        PopupItem.Action(stringResource(label), enabled = pad.has(row, col)) {
                            settings.updatePad { it.swapped(page.row, page.col, row, col) }
                            // The page follows its key.
                            nav.replace(SettingsPage.PadCell(row, col))
                        }
                    },
                onDismiss = { moving = false },
            )
        }
    }
}

/** A modifier on the Key page: its shown name, its glyph, and how a combination reads and takes it. */
private class ModifierKey(
    val name: String,
    val glyph: ImageVector,
    val on: (KeyChord) -> Boolean,
    val turned: (KeyChord) -> KeyChord,
)

private val MODIFIERS =
    listOf(
        ModifierKey("Ctrl", TastyIcons.ctrlKey, { it.ctrl }) { it.copy(ctrl = !it.ctrl) },
        ModifierKey("Alt", TastyIcons.optionKey, { it.alt }) { it.copy(alt = !it.alt) },
        ModifierKey("Shift", TastyIcons.shiftKey, { it.shift }) { it.copy(shift = !it.shift) },
        ModifierKey("Meta", TastyIcons.cmdKey, { it.meta }) { it.copy(meta = !it.meta) },
    )

private val SPECIAL_KEYS =
    listOf(
        "escape",
        "tab",
        "enter",
        "backspace",
        "delete",
        "insert",
        "up",
        "down",
        "space",
        "left",
        "right",
        "home",
        "pageup",
        "pagedown",
        "end",
    )
private val LETTER_KEYS = ('a'..'z').map(Char::toString)
private val DIGIT_KEYS = "1234567890".map(Char::toString)
private val SYMBOL_KEYS = listOf("minus", "=", ",", ".", ";", "'", "[", "]", "\\", "`", "/")
private val FUNCTION_KEYS = (1..12).map { "f$it" }

/** Every key the Key page offers, by its stored name. */
internal val PICKABLE_KEYS = SPECIAL_KEYS + LETTER_KEYS + DIGIT_KEYS + SYMBOL_KEYS + FUNCTION_KEYS

/**
 * Picks the key of a cell by touch alone: every key by group, and the modifiers in a bar that
 * stays at the bottom. Modifiers alone are no key, so they wait here until one is picked.
 */
@Composable
private fun KeyPage(
    page: SettingsPage.PadKeyPick,
    nav: SettingsNav,
    pad: FloatingKeys,
    settings: AppSettings,
) {
    if (!pad.has(page.row, page.col)) return Gone(nav)
    val key = pad.at(page.row, page.col)
    // The modifiers turned on before a key, kept as a combination whose key is not picked yet.
    var waiting by rememberSaveable { mutableStateOf(KeyChord(key = NO_KEY).token) }
    val chord = key?.chord ?: KeyChord.parse(waiting) ?: KeyChord(key = NO_KEY)
    val set = { next: KeyChord ->
        if (next.key == NO_KEY) {
            waiting = next.token
        } else {
            settings.updatePad { it.with(page.row, page.col, PadKey(next, it.at(page.row, page.col)?.icon)) }
        }
    }
    val group = stringResource(R.string.pad_modifiers)
    PageFrame(
        stringResource(R.string.pad_key),
        onBack = nav::up,
        sub = key?.chord?.label ?: stringResource(R.string.pad_key_none),
        bar = {
            FormBar {
                Row(
                    Modifier.fillMaxWidth().semantics { contentDescription = group },
                    horizontalArrangement = Arrangement.spacedBy(T.androidPadGap),
                ) {
                    for (modifier in MODIFIERS) {
                        PageKey(
                            label = modifier.name,
                            onClick = { set(modifier.turned(chord)) },
                            modifier = Modifier.weight(1f),
                            selected = modifier.on(chord),
                            role = Role.Checkbox,
                            name = modifier.name,
                        ) { ModifierGlyph(modifier.glyph) }
                    }
                }
            }
        },
    ) {
        RowList {
            val pick = { name: String -> set(chord.copy(key = name)) }
            keyGroup(R.string.pad_group_special, SPECIAL_KEYS, SPECIAL_COLUMNS, chord.key, rule = false, pick)
            keyGroup(R.string.pad_group_letters, LETTER_KEYS, KEY_COLUMNS, chord.key, rule = true, pick)
            keyGroup(R.string.pad_group_digits, DIGIT_KEYS, KEY_COLUMNS, chord.key, rule = true, pick)
            keyGroup(R.string.pad_group_symbols, SYMBOL_KEYS, KEY_COLUMNS, chord.key, rule = true, pick)
            keyGroup(R.string.pad_group_function, FUNCTION_KEYS, KEY_COLUMNS, chord.key, rule = true, pick)
        }
    }
}

@Composable
private fun ModifierGlyph(glyph: ImageVector) {
    Icon(glyph, contentDescription = null, tint = T.textPrimary, modifier = Modifier.width(T.iconSizeMd))
}

/** A heading and its keys in [columns] columns; a wide column also has room for a special key's name. */
private fun LazyListScope.keyGroup(
    heading: Int,
    keys: List<String>,
    columns: Int,
    current: String,
    rule: Boolean,
    onPick: (String) -> Unit,
) {
    item { GroupHeading(stringResource(heading), rule = rule) }
    item {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(start = T.androidPopupPaddingX, end = T.androidPopupPaddingX, bottom = T.spaceMd),
            verticalArrangement = Arrangement.spacedBy(T.androidPadGap),
        ) {
            for (line in keys.chunked(columns)) {
                Row(horizontalArrangement = Arrangement.spacedBy(T.androidPadGap)) {
                    for (key in line) {
                        val name = KeyChord(key = key).keyName
                        val named = columns == SPECIAL_COLUMNS
                        PageKey(
                            label = name,
                            onClick = { onPick(key) },
                            modifier = Modifier.weight(1f),
                            selected = key == current,
                            role = Role.RadioButton,
                            name = name.takeIf { named },
                        ) {
                            if (!named) {
                                KeyGlyph(key, T.textPrimary)
                            } else if (hasKeyGlyph(key)) {
                                KeyGlyph(key, T.textPrimary, T.iconSizeMd)
                            }
                        }
                    }
                    repeat(columns - line.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** The Icon page of a key: its own picture first, then the icons a button can take. */
@Composable
private fun PadIconPage(
    page: SettingsPage.PadIcon,
    nav: SettingsNav,
    pad: FloatingKeys,
    settings: AppSettings,
) {
    val key = pad.at(page.row, page.col) ?: return Gone(nav)
    val easy by settings.easy.collectAsStateWithLifecycle()
    val choose = { icon: IconRef? ->
        settings.updatePad { now ->
            now.at(page.row, page.col)?.let { now.with(page.row, page.col, it.copy(icon = icon)) } ?: now
        }
    }
    IconPage(
        page,
        nav,
        easy,
        settings,
        selected = key.icon,
        fallback = IconRef.Tasty("command"),
        own = OwnIcon({ choose(null) }) { ink -> KeyFace(key.copy(icon = null), easy.icons, ink) },
        choose = choose,
    )
}

/** The key of a combination that has none yet. */
private const val NO_KEY = "none"
private const val SPECIAL_COLUMNS = 3
private const val KEY_COLUMNS = 6
