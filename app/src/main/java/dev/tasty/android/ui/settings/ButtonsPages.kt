package dev.tasty.android.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tasty.android.settings.ActionGroup
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.IconRef
import dev.tasty.android.settings.QuickEntry
import dev.tasty.android.settings.UserIcon
import dev.tasty.android.settings.Words
import dev.tasty.android.settings.allItems
import dev.tasty.android.ui.InputPopup
import dev.tasty.android.ui.ListPopup
import dev.tasty.android.ui.PageBandView
import dev.tasty.android.ui.PopupFrame
import dev.tasty.android.ui.PopupItem
import dev.tasty.android.ui.QUICK_ICONS
import dev.tasty.android.ui.QuickIcon
import dev.tasty.android.ui.SvgIcon
import dev.tasty.android.ui.SvgRead
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.defaultIcon
import dev.tasty.android.ui.defaultLabel
import dev.tasty.android.ui.label
import dev.tasty.android.ui.or
import dev.tasty.android.ui.parts.Band
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.Mark
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.Reason
import dev.tasty.android.ui.parts.RowButton
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.RowNote
import dev.tasty.android.ui.parts.RowValue
import dev.tasty.android.ui.parts.TitleAction
import dev.tasty.android.ui.quickIconLabel
import dev.tasty.android.ui.remote.PopupActions
import dev.tasty.android.ui.remote.PopupBody
import dev.tasty.android.ui.remote.displayName
import dev.tasty.android.ui.windowSize
import dev.tasty.android.workspace.QuickArrangement
import dev.tasty.android.workspace.buttonSlots
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import dev.tasty.android.ui.TastyTokens as T

/**
 * The pages of the Easy controls buttons, under Settings › Accessibility: the list of buttons, a
 * button's or an item's page, a menu's page and the Icon page. Every change is kept at once.
 */
@Composable
internal fun ButtonsPages(
    page: SettingsPage,
    nav: SettingsNav,
) {
    val settings = AppSettings.of(LocalContext.current)
    val easy by settings.easy.collectAsStateWithLifecycle()
    when (page) {
        SettingsPage.Buttons -> {
            ButtonsPage(nav, easy, settings)
        }

        is SettingsPage.Entry -> {
            EntryPage(page, nav, easy, settings)
        }

        is SettingsPage.Menu -> {
            MenuPage(page, nav, easy, settings)
        }

        is SettingsPage.Icon -> {
            ButtonIconPage(page, nav, easy, settings)
        }

        SettingsPage.Root, SettingsPage.Layouts, SettingsPage.SpareLayouts,
        is SettingsPage.Layout, is SettingsPage.LayoutBay,
        SettingsPage.General, SettingsPage.Accessibility, SettingsPage.Keys,
        is SettingsPage.KeysGroup, is SettingsPage.KeysAction, is SettingsPage.KeysPreset, SettingsPage.Transfer,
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
}

/** What a button or an item does, for its row's detail line. */
@Composable
private fun entryDetail(entry: QuickEntry): String =
    when (entry) {
        is QuickEntry.Run -> stringResource(R.string.qa_detail_run, stringResource(entry.action.label))
        is QuickEntry.Menu -> pluralStringResource(R.plurals.qa_detail_menu, entry.items.size, entry.items.size)
    }

/** A new entry of [kind] for [easy]: a run button runs New tab; a menu takes the next free number. */
private fun newEntry(
    easy: EasyControls,
    menu: Boolean,
    button: Boolean,
): QuickEntry {
    val entry = if (menu) QuickEntry.Menu(easy.nextMenuNumber()) else QuickEntry.Run(AppAction.NewTab)
    if (!button) return entry
    val icon = defaultIcon(entry)
    return when (entry) {
        is QuickEntry.Run -> entry.copy(icon = icon)
        is QuickEntry.Menu -> entry.copy(icon = icon)
    }
}

/** The list Add button and Add item open: the two kinds. [depthFull] keeps Open a menu out of reach and says why. */
@Composable
private fun KindList(
    title: String,
    depthFull: Boolean,
    onDismiss: () -> Unit,
    current: Boolean? = null,
    onPick: (menu: Boolean) -> Unit,
) {
    ListPopup(
        title = title,
        sub = if (depthFull) stringResource(R.string.qa_limit_depth) else null,
        items =
            listOf(
                PopupItem.Action(stringResource(R.string.qa_kind_run), current = current == false) { onPick(false) },
                PopupItem.Action(
                    stringResource(R.string.qa_kind_menu),
                    enabled = !depthFull,
                    current = current == true,
                ) { onPick(true) },
            ),
        onDismiss = onDismiss,
    )
}

/** The list a row's More button opens: move up, move down, then remove after a rule. */
@Composable
internal fun RowMenu(
    name: String,
    index: Int,
    count: Int,
    onDismiss: () -> Unit,
    onMove: (Int) -> Unit,
    onRemove: () -> Unit,
) {
    ListPopup(
        title = name,
        items =
            listOf(
                PopupItem.Action(stringResource(R.string.qa_move_up), enabled = index > 0) { onMove(-1) },
                PopupItem.Action(stringResource(R.string.qa_move_down), enabled = index < count - 1) { onMove(1) },
                PopupItem.Action(stringResource(R.string.qa_remove), rule = true, onClick = onRemove),
            ),
        onDismiss = onDismiss,
    )
}

/** A question over a page: [title], [body], then Cancel and [ok]. */
@Composable
internal fun Confirm(
    title: String,
    body: String,
    ok: String,
    onDismiss: () -> Unit,
    onOk: () -> Unit,
) {
    PopupFrame(title, onDismiss) {
        PopupBody { Text(body, color = T.textPrimary, fontSize = T.androidPopupFontSize) }
        PopupActions(
            stringResource(R.string.btn_cancel) to onDismiss,
            ok to {
                onDismiss()
                onOk()
            },
        )
    }
}

/** Asks before the menu [entry] goes, with how many items go with it. A run entry goes at once. */
@Composable
private fun RemoveConfirm(
    entry: QuickEntry.Menu,
    onDismiss: () -> Unit,
    onRemove: () -> Unit,
) {
    val count = entry.allItems()
    Confirm(
        title = stringResource(R.string.qa_remove_title, entry.label()),
        body = pluralStringResource(R.plurals.qa_remove_menu_body, count, count),
        ok = stringResource(R.string.qa_remove),
        onDismiss = onDismiss,
        onOk = onRemove,
    )
}

/** Which row's More list is open, and which menu row asks before it goes. */
private class RowsState {
    var more by mutableStateOf<Int?>(null)
    var removing by mutableStateOf<Int?>(null)
}

/**
 * The rows of a list of entries, buttons or a menu's items: each opens its page, and its More
 * button opens the list that moves and removes it. [under] marks the buttons the bar puts under `…`.
 */
private fun LazyListScope.entryRows(
    entries: List<QuickEntry>,
    path: List<Int>,
    nav: SettingsNav,
    icons: Map<String, UserIcon>,
    under: Set<Int>,
    buttons: Boolean,
    state: RowsState,
) {
    entries.forEachIndexed { i, entry ->
        item {
            ListRow(
                name = entry.label(),
                lead =
                    if (buttons) {
                        {
                            QuickIcon(
                                entry.icon,
                                defaultIcon(entry),
                                T.textSecondary,
                                enabled = true,
                                user = (entry.icon as? IconRef.User)?.let { icons[it.file] },
                            )
                        }
                    } else {
                        null
                    },
                detail = entryDetail(entry),
                end = if (i in under) ({ Mark(stringResource(R.string.qa_in_more)) }) else null,
                button = {
                    RowButton(
                        TastyIcons.more,
                        stringResource(R.string.qa_row_actions),
                        { state.more = i },
                        held = state.more == i,
                    )
                },
                onClick = { nav.open(SettingsPage.Entry(path + i)) },
            )
        }
    }
}

/** The popups of [entryRows]: a row's More list, and the question before a menu goes. */
@Composable
private fun EntryRowPopups(
    entries: List<QuickEntry>,
    path: List<Int>,
    settings: AppSettings,
    state: RowsState,
) {
    state.more?.let { i ->
        val entry = entries.getOrNull(i) ?: return@let
        RowMenu(
            name = entry.label(),
            index = i,
            count = entries.size,
            onDismiss = { state.more = null },
            onMove = { by -> settings.updateEasy { it.moved(path + i, by) } },
            onRemove = {
                if (entry is QuickEntry.Menu) {
                    state.removing = i
                } else {
                    settings.updateEasy { it.removed(path + i) }
                }
            },
        )
    }
    state.removing?.let { i ->
        val entry = entries.getOrNull(i) as? QuickEntry.Menu ?: return@let
        RemoveConfirm(entry, onDismiss = { state.removing = null }) { settings.updateEasy { it.removed(path + i) } }
    }
}

/**
 * Settings › Accessibility › Buttons: the buttons from the bar's left to its right. Add asks the
 * kind, puts the new button last and opens its page; with ten it stays in place, not available.
 */
@Composable
private fun ButtonsPage(
    nav: SettingsNav,
    easy: EasyControls,
    settings: AppSettings,
) {
    val count = easy.buttons.size
    val full = count >= EasyControls.MAX_BUTTONS
    var adding by remember { mutableStateOf(false) }
    val rows = remember { RowsState() }
    val layouts by settings.layouts.collectAsStateWithLifecycle()
    val shown = layouts.shown(windowSize())
    val add = TitleAction(TastyIcons.plus, stringResource(R.string.qa_add_button), enabled = !full) { adding = true }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // The buttons' arrangement in the window now, as the tab bar or the bay that holds them has it.
        val slots = shown.buttonSlots(maxWidth, maxHeight, count)
        val list = shown.setup.list && shown.setup.bayOf(BayWidget.Buttons) == null
        val under = QuickArrangement.of(count, slots, list).more.toSet()
        PageFrame(
            stringResource(R.string.a11y_buttons),
            onBack = nav::up,
            sub = stringResource(R.string.qa_buttons_sub, count),
            actions = listOf(add),
        ) {
            RowList {
                item { PageBandView(nav, SettingsPage.Buttons) }
                if (full) item { Band(tone = FeedbackTone.Info, text = stringResource(R.string.qa_limit_buttons)) }
                if (count == 0) item { EmptyText(stringResource(R.string.qa_buttons_empty)) }
                entryRows(easy.buttons, emptyList(), nav, easy.icons, under, buttons = true, rows)
            }
        }
        EntryRowPopups(easy.buttons, emptyList(), settings, rows)
        if (adding) {
            KindList(
                stringResource(R.string.qa_add_button),
                depthFull = false,
                onDismiss = { adding = false },
            ) { menu ->
                adding = false
                settings.updateEasy { it.added(emptyList(), newEntry(it, menu, button = true)) }
                nav.open(SettingsPage.Entry(listOf(count)))
            }
        }
    }
}

/** A text block in place of rows: body size, secondary ink. */
@Composable
private fun EmptyText(text: String) {
    Text(
        text,
        modifier = Modifier.fillMaxWidth().padding(horizontal = T.androidPopupPaddingX, vertical = T.spaceMd),
        color = T.textSecondary,
        fontSize = T.fontSizeBody,
    )
}

/** Goes up when the entry this page is about is gone, as after an import. */
@Composable
internal fun Gone(nav: SettingsNav) {
    LaunchedEffect(Unit) { nav.up() }
}

/**
 * A button's page, or a menu item's (no Icon row, and its level on the second line): kind, name,
 * icon, then the action or the menu, and Remove last.
 */
@Composable
private fun EntryPage(
    page: SettingsPage.Entry,
    nav: SettingsNav,
    easy: EasyControls,
    settings: AppSettings,
) {
    val path = page.path
    val entry = easy.at(path) ?: return Gone(nav)
    val item = path.size > 1
    // A menu item's level is the level of the menu it opens, or of the menu it is in.
    val level = if (entry is QuickEntry.Menu) path.size else path.size - 1
    var popup by remember { mutableStateOf<EntryPopup?>(null) }
    val update = { next: QuickEntry -> settings.updateEasy { it.replaced(path, next) } }
    val remove = {
        nav.up()
        settings.updateEasy { it.removed(path) }
    }
    val name = entry.label()
    Box(Modifier.fillMaxSize()) {
        PageFrame(
            name,
            onBack = nav::up,
            sub = if (item) stringResource(R.string.qa_level, level) else null,
        ) {
            RowList {
                item { PageBandView(nav, page) }
                item {
                    ListRow(
                        stringResource(R.string.qa_kind),
                        end = {
                            RowValue(
                                stringResource(
                                    if (entry is QuickEntry.Menu) R.string.qa_kind_menu else R.string.qa_kind_run,
                                ),
                            )
                        },
                        held = popup == EntryPopup.Kind,
                    ) { popup = EntryPopup.Kind }
                }
                item {
                    ListRow(
                        stringResource(R.string.qa_name),
                        detail = if (entry.name == Words.Default) stringResource(R.string.qa_name_default) else null,
                        end = { RowValue(name) },
                        endWide = true,
                        held = popup == EntryPopup.Name,
                    ) { popup = EntryPopup.Name }
                }
                if (!item) {
                    item {
                        ListRow(
                            stringResource(R.string.qa_icon),
                            end = {
                                QuickIcon(
                                    entry.icon,
                                    defaultIcon(entry),
                                    T.iconButtonFg,
                                    enabled = true,
                                    user = (entry.icon as? IconRef.User)?.let { easy.icons[it.file] },
                                )
                            },
                            chevron = true,
                        ) { nav.open(SettingsPage.Icon(path)) }
                    }
                }
                item {
                    when (entry) {
                        is QuickEntry.Menu -> {
                            ListRow(
                                stringResource(R.string.qa_menu_items),
                                end = {
                                    RowValue(
                                        pluralStringResource(
                                            R.plurals.qa_items_count,
                                            entry.items.size,
                                            entry.items.size,
                                        ),
                                    )
                                },
                                chevron = true,
                            ) { nav.open(SettingsPage.Menu(path)) }
                        }

                        is QuickEntry.Run -> {
                            Column {
                                ListRow(
                                    stringResource(R.string.qa_action),
                                    end = { RowValue(stringResource(entry.action.label)) },
                                    endWide = true,
                                    held = popup == EntryPopup.Action,
                                ) { popup = EntryPopup.Action }
                                if (entry.action.changesLayout) {
                                    RowNote { Reason(stringResource(R.string.size_action_detail)) }
                                }
                            }
                        }
                    }
                }
                item {
                    ListRow(
                        stringResource(if (item) R.string.qa_remove_item else R.string.qa_remove_button),
                        rule = true,
                        held = popup == EntryPopup.Remove,
                    ) { if (entry is QuickEntry.Menu) popup = EntryPopup.Remove else remove() }
                }
            }
        }
        val close = { popup = null }
        when (popup) {
            EntryPopup.Kind -> {
                // An item in a menu at the last level cannot open a menu of its own.
                val depthFull = entry is QuickEntry.Run && level >= EasyControls.MAX_LEVEL
                KindList(
                    stringResource(R.string.qa_kind),
                    depthFull,
                    onDismiss = close,
                    current = entry is QuickEntry.Menu,
                ) { menu ->
                    close()
                    when {
                        menu && entry is QuickEntry.Run -> {
                            update(
                                QuickEntry.Menu(
                                    easy.nextMenuNumber(),
                                    name = entry.name.takeIf { it is Words.Own } ?: Words.Default,
                                    icon = entry.icon,
                                ),
                            )
                        }

                        !menu && entry is QuickEntry.Menu -> {
                            popup = EntryPopup.KindToRun
                        }

                        else -> {}
                    }
                }
            }

            EntryPopup.KindToRun -> {
                val menu = entry as? QuickEntry.Menu
                if (menu != null) {
                    val count = menu.allItems()
                    Confirm(
                        title = stringResource(R.string.qa_kind_title),
                        body = pluralStringResource(R.plurals.qa_kind_body, count, count),
                        ok = stringResource(R.string.qa_kind_ok),
                        onDismiss = close,
                    ) {
                        update(
                            QuickEntry.Run(
                                AppAction.NewTab,
                                name = menu.name.takeIf { it is Words.Own } ?: Words.Default,
                                icon = menu.icon,
                            ),
                        )
                    }
                }
            }

            EntryPopup.Name -> {
                val default = defaultLabel(entry)
                InputPopup(
                    title = stringResource(R.string.qa_name),
                    initial = if (entry.name == Words.Default) "" else name,
                    placeholder = default,
                    confirmLabel = stringResource(R.string.btn_save),
                    cancelLabel = stringResource(R.string.btn_cancel),
                    onConfirm = { text ->
                        val words = if (text.isEmpty() || text == default) Words.Default else Words.Own(text)
                        update(
                            when (entry) {
                                is QuickEntry.Run -> entry.copy(name = words)
                                is QuickEntry.Menu -> entry.copy(name = words)
                            },
                        )
                    },
                    onDismiss = close,
                    blankConfirms = true,
                )
            }

            EntryPopup.Action -> {
                val run = entry as? QuickEntry.Run
                if (run != null) ActionList(run.action, onDismiss = close) { update(run.copy(action = it)) }
            }

            EntryPopup.Remove -> {
                val menu = entry as? QuickEntry.Menu
                if (menu != null) RemoveConfirm(menu, onDismiss = close) { remove() }
            }

            null -> {}
        }
    }
}

/** The popups a button's page opens. */
private enum class EntryPopup { Kind, KindToRun, Name, Action, Remove }

/**
 * The actions by group, the check on [current], then the floating keys, the bays and Close menu,
 * each in a group of its own.
 */
@Composable
private fun ActionList(
    current: AppAction,
    onDismiss: () -> Unit,
    onPick: (AppAction) -> Unit,
) {
    val items = mutableListOf<PopupItem>()
    val groups = KEY_GROUPS - ActionGroup.Bays + listOf(ActionGroup.FloatingKeys, ActionGroup.Bays, ActionGroup.Menu)
    groups.forEachIndexed { gi, group ->
        items += PopupItem.Heading(stringResource(group.label), rule = gi > 0)
        for (action in AppAction.entries.filter { it.group == group }) {
            items += PopupItem.Action(stringResource(action.label), current = action == current) { onPick(action) }
        }
    }
    ListPopup(title = stringResource(R.string.qa_action), items = items, onDismiss = onDismiss)
}

/**
 * A menu's page: its level on the second line, its description, its items, and Add item. At the
 * last level an item cannot open a menu.
 */
@Composable
private fun MenuPage(
    page: SettingsPage.Menu,
    nav: SettingsNav,
    easy: EasyControls,
    settings: AppSettings,
) {
    val path = page.path
    val menu = easy.at(path) as? QuickEntry.Menu ?: return Gone(nav)
    val level = path.size
    var editing by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    val rows = remember { RowsState() }
    val note = menu.note.or("").takeIf { it.isNotBlank() }
    Box(Modifier.fillMaxSize()) {
        PageFrame(menu.label(), onBack = nav::up, sub = stringResource(R.string.qa_level, level)) {
            RowList {
                item { PageBandView(nav, page) }
                item {
                    ListRow(
                        stringResource(R.string.qa_description),
                        detail = stringResource(R.string.qa_description_detail),
                        end = { RowValue(note ?: stringResource(R.string.compare_none)) },
                        held = editing,
                    ) { editing = true }
                }
                item { GroupHeading(stringResource(R.string.qa_items_heading), rule = true) }
                entryRows(menu.items, path, nav, easy.icons, emptySet(), buttons = false, rows)
                item {
                    ListRow(stringResource(R.string.qa_add_item), icon = TastyIcons.plus, held = adding) {
                        adding = true
                    }
                }
            }
        }
        EntryRowPopups(menu.items, path, settings, rows)
        if (editing) {
            InputPopup(
                title = stringResource(R.string.qa_description),
                initial = note.orEmpty(),
                placeholder = "",
                confirmLabel = stringResource(R.string.btn_save),
                cancelLabel = stringResource(R.string.btn_cancel),
                onConfirm = { text ->
                    val words = if (text.isEmpty()) Words.Default else Words.Own(text)
                    settings.updateEasy { it.replaced(path, menu.copy(note = words)) }
                },
                onDismiss = { editing = false },
                blankConfirms = true,
            )
        }
        if (adding) {
            KindList(
                stringResource(R.string.qa_add_item),
                depthFull = level >= EasyControls.MAX_LEVEL,
                onDismiss = { adding = false },
            ) { kind ->
                adding = false
                val at = menu.items.size
                settings.updateEasy { it.added(path, newEntry(it, kind, button = false)) }
                nav.open(SettingsPage.Entry(path + at))
            }
        }
    }
}

/** An SVG read and waiting for how to draw it. */
private class PickedSvg(
    val name: String,
    val bytes: ByteArray,
    val vector: ImageVector,
)

/** The Icon page of the button at the page's path. */
@Composable
private fun ButtonIconPage(
    page: SettingsPage.Icon,
    nav: SettingsNav,
    easy: EasyControls,
    settings: AppSettings,
) {
    val path = page.path
    val entry = easy.at(path) ?: return Gone(nav)
    IconPage(
        page,
        nav,
        easy,
        settings,
        selected = entry.icon ?: defaultIcon(entry),
        fallback = defaultIcon(entry),
        choose = { icon ->
            settings.updateEasy { e ->
                when (val now = e.at(path)) {
                    is QuickEntry.Run -> e.replaced(path, now.copy(icon = icon))
                    is QuickEntry.Menu -> e.replaced(path, now.copy(icon = icon))
                    null -> e
                }
            }
        },
    )
}

/** The picture a floating key draws from the key itself, the first choice of its Icon page. */
internal class OwnIcon(
    val choose: () -> Unit,
    val glyph: @Composable (ink: Color) -> Unit,
)

/**
 * The Icon page: the app's icons, then the user's SVGs and Add SVG. A tap gives an icon to [choose]
 * at once. An added file is asked how to draw it, then copied into the app and picked. The files
 * nothing uses are deleted when the page opens. With [own] that picture comes first, and is the
 * one in effect while [selected] is null. An icon that cannot be drawn shows [fallback].
 */
@Composable
internal fun IconPage(
    page: SettingsPage,
    nav: SettingsNav,
    easy: EasyControls,
    settings: AppSettings,
    selected: IconRef?,
    fallback: IconRef.Tasty,
    choose: (IconRef) -> Unit,
    own: OwnIcon? = null,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { settings.sweepIcons() }
    var picked by remember { mutableStateOf<PickedSvg?>(null) }
    val failed = { name: String, why: Int ->
        nav.band(
            page,
            PageBand(FeedbackTone.Error, resources.getString(why), resources.getString(R.string.qa_svg_failed, name)),
        )
    }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val name =
                    runCatching { displayName(context.contentResolver, uri) }.getOrNull()
                        ?: uri.lastPathSegment.orEmpty()
                val bytes =
                    withContext(Dispatchers.IO) {
                        try {
                            context.contentResolver.openInputStream(uri)?.use { readAtMost(it, SvgIcon.MAX_BYTES + 1) }
                        } catch (_: IOException) {
                            null
                        } catch (_: SecurityException) {
                            null
                        }
                    }
                if (bytes == null) {
                    failed(name, R.string.qa_svg_unreadable)
                    return@launch
                }
                when (val read = withContext(Dispatchers.Default) { SvgIcon.read(bytes) }) {
                    SvgRead.NotSvg -> {
                        failed(name, R.string.qa_svg_not_svg)
                    }

                    SvgRead.CantDraw -> {
                        failed(name, R.string.qa_svg_cant_draw)
                    }

                    is SvgRead.Drawn -> {
                        // A path the vector cannot take is found only when it is made.
                        val vector = runCatching { read.drawing.toVector() }.getOrNull()
                        if (vector == null) {
                            failed(name, R.string.qa_svg_cant_draw)
                        } else {
                            nav.band(page, null)
                            picked = PickedSvg(name, bytes, vector)
                        }
                    }
                }
            }
        }
    Box(Modifier.fillMaxSize()) {
        PageFrame(stringResource(R.string.qa_icon), onBack = nav::up) {
            RowList {
                item { PageBandView(nav, page) }
                if (own != null) {
                    item { GroupHeading(stringResource(R.string.pad_icon_own)) }
                    item {
                        Box(Modifier.padding(horizontal = T.spaceSm)) {
                            IconCell(
                                stringResource(R.string.pad_icon_own),
                                selected == null,
                                own.choose,
                                own.glyph,
                            )
                        }
                    }
                }
                item { GroupHeading(stringResource(R.string.qa_icons_tasty), rule = own != null) }
                item {
                    FlowRow(Modifier.fillMaxWidth().padding(horizontal = T.spaceSm)) {
                        for ((name, vector) in QUICK_ICONS) {
                            val ref = IconRef.Tasty(name)
                            IconCell(quickIconLabel(name), selected == ref, { choose(ref) }) { ink ->
                                Icon(
                                    vector,
                                    contentDescription = null,
                                    tint = ink,
                                    modifier = Modifier.size(T.iconSizeMd),
                                )
                            }
                        }
                    }
                }
                item { GroupHeading(stringResource(R.string.qa_icons_yours), rule = true) }
                if (easy.icons.isNotEmpty()) {
                    item {
                        FlowRow(Modifier.fillMaxWidth().padding(horizontal = T.spaceSm)) {
                            for (icon in easy.icons.values) {
                                val ref = IconRef.User(icon.file)
                                IconCell(icon.file, selected == ref, { choose(ref) }) { ink ->
                                    QuickIcon(ref, fallback, ink, enabled = true, user = icon)
                                }
                            }
                        }
                    }
                }
                item {
                    ListRow(stringResource(R.string.qa_add_svg), icon = TastyIcons.plus, held = picked != null) {
                        picker.launch(arrayOf("*/*"))
                    }
                }
            }
        }
        picked?.let { svg ->
            val add = { colored: Boolean ->
                val icon = settings.addIcon(svg.bytes, colored)
                choose(IconRef.User(icon.file))
            }
            ListPopup(
                title = svg.name,
                sub = stringResource(R.string.qa_svg_color_sub),
                items =
                    listOf(
                        PopupItem.Action(
                            stringResource(R.string.qa_svg_color_theme),
                            icon = { enabled ->
                                Icon(
                                    svg.vector,
                                    contentDescription = null,
                                    tint = if (enabled) T.textSecondary else T.textDisabled,
                                    modifier = Modifier.size(T.iconSizeMd),
                                )
                            },
                        ) { add(false) },
                        PopupItem.Action(
                            stringResource(R.string.qa_svg_color_file),
                            icon = {
                                Image(
                                    rememberVectorPainter(svg.vector),
                                    contentDescription = null,
                                    modifier = Modifier.size(T.iconSizeMd),
                                )
                            },
                        ) { add(true) },
                    ),
                onDismiss = { picked = null },
            )
        }
    }
}

/**
 * One icon cell, a row unit square, the glyph drawn by [glyph] in the middle with the ink it is
 * given. The selected cell has a selection bar along its bottom and its glyph in primary ink.
 */
@Composable
private fun IconCell(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    glyph: @Composable (ink: Color) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        Modifier
            .size(T.androidPopupRowHeight)
            .background(if (pressed) T.overlayActive else Color.Transparent)
            .clickable(interactionSource = interaction, indication = null, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        glyph(if (selected) T.textPrimary else T.iconButtonFg)
        if (selected) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(start = T.spaceSm, end = T.spaceSm, bottom = T.spaceXs)
                    .fillMaxWidth()
                    .height(T.selectionEdgeWidth)
                    .background(T.accentPrimary),
            )
        }
    }
}

/** Up to [most] bytes of [input]: enough to tell a file that is too large from one that is not. */
private fun readAtMost(
    input: InputStream,
    most: Int,
): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(BUFFER)
    while (out.size() < most) {
        val read = input.read(buffer, 0, minOf(buffer.size, most - out.size()))
        if (read < 0) break
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

private const val BUFFER = 8192
