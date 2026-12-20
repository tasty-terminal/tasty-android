package dev.tasty.android.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.Bay
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.BayWidth
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.ScreenSize
import dev.tasty.android.settings.ScreenSizes
import dev.tasty.android.settings.SizeEntry
import dev.tasty.android.settings.SizeSetup
import dev.tasty.android.ui.ListPopup
import dev.tasty.android.ui.PopupItem
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.name
import dev.tasty.android.ui.named
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.Mark
import dev.tasty.android.ui.parts.MarkTone
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.RowButton
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.RowSwitch
import dev.tasty.android.ui.parts.RowValue
import dev.tasty.android.ui.windowSize
import io.github.tasty_terminal.tasty.R
import dev.tasty.android.ui.TastyTokens as T

/**
 * The pages of Settings › Layout: the sizes with settings of their own, one size, and one of
 * its bays. Every change is kept at once, also for a size the window does not have now.
 */
@Composable
internal fun SizesPages(
    page: SettingsPage,
    nav: SettingsNav,
) {
    val settings = AppSettings.of(LocalContext.current)
    val sizes by settings.sizes.collectAsStateWithLifecycle()
    val window = windowSize()
    if (page == SettingsPage.Sizes) {
        SizesPage(nav, sizes, window, settings)
        return
    }
    val shown = (page as? SettingsPage.Size)?.size ?: (page as? SettingsPage.SizeBay)?.size ?: return
    val entry = sizes.entries.firstOrNull { it.size == shown } ?: return Gone(nav)
    if (page is SettingsPage.SizeBay) {
        BayPage(page.edge, entry, nav, settings)
    } else {
        SizePage(entry, nav, sizes, window, settings)
    }
}

/** Changes the settings of [size], a size that has its own, by [change]. */
private fun AppSettings.updateSetup(
    size: ScreenSize,
    change: (SizeSetup) -> SizeSetup,
) = updateSizes { it.changed(size, change) }

@Composable
private fun NowMark() = Mark(stringResource(R.string.size_now), tone = MarkTone.Info, glyph = false)

@Composable
private fun SizesPage(
    nav: SettingsNav,
    sizes: ScreenSizes,
    window: ScreenSize,
    settings: AppSettings,
) {
    val inUse = sizes.inUse(window)
    PageFrame(stringResource(R.string.size_title), onBack = nav::up) {
        RowList {
            item { SummaryText(stringResource(R.string.size_note)) }
            for (entry in sizes.entries) {
                item {
                    val more = entry.uses.size
                    ListRow(
                        entry.size.name(),
                        detail =
                            if (more == 0) {
                                entry.size.numbers
                            } else {
                                pluralStringResource(R.plurals.size_also, more, more, entry.size.numbers)
                            },
                        end = if (entry == inUse) ({ NowMark() }) else null,
                        chevron = true,
                    ) { nav.open(SettingsPage.Size(entry.size)) }
                }
            }
            item {
                ListRow(
                    stringResource(R.string.size_add),
                    icon = TastyIcons.plus,
                    detail = window.named(),
                    rule = true,
                    enabled = !sizes.own(window),
                    reason = stringResource(R.string.size_add_done),
                ) {
                    settings.updateSizes { it.setUp(window) }
                    settings.sizes.value
                        .entryOf(window)
                        ?.let { nav.open(SettingsPage.Size(it.size)) }
                }
            }
        }
    }
}

/** What a size's page has open. */
private sealed interface SizePopup {
    data class Use(
        val size: ScreenSize,
    ) : SizePopup

    data object Reset : SizePopup

    data object Remove : SizePopup
}

@Composable
private fun SizePage(
    entry: SizeEntry,
    nav: SettingsNav,
    sizes: ScreenSizes,
    window: ScreenSize,
    settings: AppSettings,
) {
    val size = entry.size
    val setup = entry.setup
    val easy by settings.easy.collectAsStateWithLifecycle()
    val pad by settings.pad.collectAsStateWithLifecycle()
    var popup by remember { mutableStateOf<SizePopup?>(null) }
    val now = sizes.match(window)
    Box(Modifier.fillMaxSize()) {
        PageFrame(size.name(), onBack = nav::up, sub = size.numbers) {
            RowList {
                item {
                    Box(
                        Modifier.fillMaxWidth().padding(vertical = T.spaceLg, horizontal = T.androidPopupPaddingX),
                        contentAlignment = Alignment.Center,
                    ) { ScreenPicture(size, setup, easy.buttons.size, pad, size.named()) }
                }
                item { GroupHeading(stringResource(R.string.size_bars_heading), rule = true) }
                for (edge in Edge.entries) {
                    item {
                        val bay = setup.bay(edge)
                        ListRow(
                            stringResource(edge.label),
                            detail = if (bay.on) widgetNames(bay) else null,
                            end = { RowValue(stringResource(if (bay.on) R.string.value_on else R.string.value_off)) },
                            chevron = true,
                        ) { nav.open(SettingsPage.SizeBay(size, edge)) }
                    }
                }
                item { GroupHeading(stringResource(R.string.size_show_heading), rule = true) }
                item {
                    ListRow(
                        stringResource(R.string.a11y_easy),
                        detail = stringResource(setup.bayOf(BayWidget.Buttons)?.label ?: R.string.size_in_tab_bar),
                        end = { RowSwitch(setup.easy) },
                    ) { settings.updateSetup(size) { it.copy(easy = !it.easy) } }
                }
                item {
                    ListRow(
                        stringResource(R.string.size_list),
                        detail = stringResource(R.string.size_in_tab_bar),
                        end = { RowSwitch(setup.list) },
                    ) { settings.updateSetup(size) { it.copy(list = !it.list) } }
                }
                item {
                    val turns = easy.runs(AppAction.ToggleFloatingKeys)
                    ListRow(
                        stringResource(R.string.pad_name),
                        detail = stringResource(if (turns) R.string.size_action_turns else R.string.pad_detail),
                        end = { RowSwitch(setup.pad) },
                    ) { settings.updateSetup(size) { it.copy(pad = !it.pad) } }
                }
                if (entry.uses.isNotEmpty()) {
                    item { GroupHeading(stringResource(R.string.size_shared_heading), rule = true) }
                }
                for (use in entry.uses) {
                    item {
                        ListRow(
                            use.name(),
                            detail = use.numbers,
                            end = if (use == now) ({ NowMark() }) else null,
                            held = popup == SizePopup.Use(use),
                        ) { popup = SizePopup.Use(use) }
                    }
                }
                item {
                    ListRow(
                        stringResource(R.string.size_reset),
                        rule = true,
                        enabled = setup != SizeSetup.defaultFor(size),
                        reason = stringResource(R.string.size_reset_done),
                        held = popup == SizePopup.Reset,
                    ) { popup = SizePopup.Reset }
                }
                item {
                    ListRow(
                        stringResource(R.string.size_remove),
                        enabled = sizes.inUse(window) != entry,
                        reason = stringResource(R.string.size_remove_now),
                        held = popup == SizePopup.Remove,
                    ) { popup = SizePopup.Remove }
                }
            }
        }
        val close = { popup = null }
        when (val open = popup) {
            is SizePopup.Use -> {
                ListPopup(
                    title = open.size.named(),
                    items =
                        listOf(
                            PopupItem.Action(stringResource(R.string.size_own)) {
                                settings.updateSizes { it.setUp(open.size) }
                            },
                            PopupItem.Action(stringResource(R.string.size_forget)) {
                                settings.updateSizes { it.forgotten(open.size) }
                            },
                        ),
                    onDismiss = close,
                )
            }

            SizePopup.Reset -> {
                ResetConfirm(entry, close) { settings.updateSizes { it.defaulted(size) } }
            }

            SizePopup.Remove -> {
                // The page goes up by itself once its size is gone.
                Confirm(
                    title = stringResource(R.string.size_remove_title, size.named()),
                    body = stringResource(R.string.size_remove_body),
                    ok = stringResource(R.string.qa_remove),
                    onDismiss = close,
                ) { settings.updateSizes { it.removed(size) } }
            }

            null -> {}
        }
    }
}

/** Asks before the size of [entry] goes back to the default layout, and says when other sizes change with it. */
@Composable
private fun ResetConfirm(
    entry: SizeEntry,
    onDismiss: () -> Unit,
    onOk: () -> Unit,
) {
    val body = stringResource(R.string.size_reset_body)
    val shared = stringResource(R.string.size_reset_shared)
    // Sentences of Japanese and Chinese follow each other without a space.
    val gap = if (LocalConfiguration.current.locales[0].language in setOf("ja", "zh")) "" else " "
    Confirm(
        title = stringResource(R.string.size_reset_title, entry.size.named()),
        body = if (entry.uses.isEmpty()) body else body + gap + shared,
        ok = stringResource(R.string.pad_reset_ok),
        onDismiss = onDismiss,
        onOk = onOk,
    )
}

/** What is on [bay], in order. */
@Composable
private fun widgetNames(bay: Bay): String {
    if (bay.widgets.isEmpty()) return stringResource(R.string.bay_none)
    val names = bay.widgets.map { stringResource(it.label) }
    return names.joinToString(" · ")
}

/** What a bay's page has open. */
private sealed interface BayPopup {
    data object Width : BayPopup

    data object Add : BayPopup

    data class More(
        val widget: BayWidget,
    ) : BayPopup
}

@Composable
private fun BayPage(
    edge: Edge,
    entry: SizeEntry,
    nav: SettingsNav,
    settings: AppSettings,
) {
    val size = entry.size
    val setup = entry.setup
    val bay = setup.bay(edge)
    var popup by remember { mutableStateOf<BayPopup?>(null) }
    val close = { popup = null }
    val update = { change: (SizeSetup) -> SizeSetup -> settings.updateSetup(size, change) }
    Box(Modifier.fillMaxSize()) {
        PageFrame(stringResource(edge.label), onBack = nav::up, sub = size.named()) {
            RowList {
                item {
                    ListRow(stringResource(R.string.bay_use), end = { RowSwitch(bay.on) }) {
                        update { it.turned(edge, !it.bay(edge).on, size.width) }
                    }
                }
                if (edge.side) {
                    item {
                        ListRow(
                            stringResource(R.string.bay_width),
                            end = { RowValue(stringResource(setup.width(edge, size.width).label)) },
                            held = popup == BayPopup.Width,
                        ) { popup = BayPopup.Width }
                    }
                }
                item { GroupHeading(stringResource(R.string.bay_widgets), rule = true) }
                for (widget in bay.widgets) {
                    item {
                        val hidden = widget == BayWidget.Buttons && !setup.easy
                        ListRow(
                            stringResource(widget.label),
                            enabled = bay.on && !hidden,
                            reason = if (bay.on) stringResource(R.string.bay_hidden) else null,
                            button = {
                                RowButton(
                                    TastyIcons.more,
                                    stringResource(R.string.qa_row_actions),
                                    { popup = BayPopup.More(widget) },
                                    enabled = bay.on,
                                    held = popup == BayPopup.More(widget),
                                )
                            },
                        )
                    }
                }
                item {
                    ListRow(
                        stringResource(R.string.bay_add),
                        icon = TastyIcons.plus,
                        enabled = bay.on,
                        reason = stringResource(R.string.bay_off_reason),
                        held = popup == BayPopup.Add,
                    ) { popup = BayPopup.Add }
                }
            }
        }
        when (val open = popup) {
            BayPopup.Width -> {
                WidthList(edge, setup, size, close) { step -> update { it.with(edge) { b -> b.copy(width = step) } } }
            }

            BayPopup.Add -> {
                AddList(edge, setup, close) { widget -> update { it.added(edge, widget) } }
            }

            is BayPopup.More -> {
                RowMenu(
                    name = stringResource(open.widget.label),
                    index = bay.widgets.indexOf(open.widget),
                    count = bay.widgets.size,
                    onDismiss = close,
                    onMove = { by -> update { it.moved(edge, open.widget, by) } },
                    onRemove = { update { it.removed(edge, open.widget) } },
                )
            }

            null -> {}
        }
    }
}

/** The widths of a sidebar. One that would leave the workspace too little is not available. */
@Composable
private fun WidthList(
    edge: Edge,
    setup: SizeSetup,
    size: ScreenSize,
    onDismiss: () -> Unit,
    onPick: (BayWidth) -> Unit,
) {
    val fits = BayWidth.entries.associateWith { setup.leavesRoom(edge, it, size.width) }
    ListPopup(
        title = stringResource(R.string.bay_width),
        sub = if (fits.values.all { it }) null else stringResource(R.string.bay_width_limit),
        items =
            BayWidth.entries.map { step ->
                PopupItem.Action(
                    stringResource(step.label),
                    enabled = fits.getValue(step),
                    current = setup.width(edge, size.width) == step,
                ) { onPick(step) }
            },
        onDismiss = onDismiss,
    )
}

/** The widgets, each with the bay it is on now. Picking one puts it last on this bay and takes it off the other. */
@Composable
private fun AddList(
    edge: Edge,
    setup: SizeSetup,
    onDismiss: () -> Unit,
    onPick: (BayWidget) -> Unit,
) {
    ListPopup(
        title = stringResource(R.string.bay_add),
        sub = if (edge.side) null else stringResource(R.string.bay_side_only),
        items =
            BayWidget.entries.map { widget ->
                val on = Edge.entries.firstOrNull { widget in setup.bay(it).widgets }
                PopupItem.Action(
                    stringResource(widget.label),
                    enabled = on != edge && widget.fits(edge),
                    value = on?.let { stringResource(it.label) },
                ) { onPick(widget) }
            },
        onDismiss = onDismiss,
    )
}
