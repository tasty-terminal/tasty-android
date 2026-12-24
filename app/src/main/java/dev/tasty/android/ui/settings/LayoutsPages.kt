package dev.tasty.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.BayWidth
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.Layout
import dev.tasty.android.settings.LayoutBay
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.ScreenSize
import dev.tasty.android.settings.SizeChoice
import dev.tasty.android.ui.ListPopup
import dev.tasty.android.ui.PageBandView
import dev.tasty.android.ui.PopupItem
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.name
import dev.tasty.android.ui.named
import dev.tasty.android.ui.numberedName
import dev.tasty.android.ui.parts.Band
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.Mark
import dev.tasty.android.ui.parts.MarkTone
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.RowButton
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.RowSwitch
import dev.tasty.android.ui.parts.RowValue
import dev.tasty.android.ui.parts.lineStyle
import dev.tasty.android.ui.windowSize
import io.github.tasty_terminal.tasty.R
import dev.tasty.android.ui.TastyTokens as T

/**
 * The pages of Settings › Layout: the layouts and the screen sizes, the spare layouts, one layout,
 * and one of its bays. Every change is kept at once, also of a layout that is not on screen.
 */
@Composable
internal fun LayoutsPages(
    page: SettingsPage,
    nav: SettingsNav,
) {
    val settings = AppSettings.of(LocalContext.current)
    val layouts by settings.layouts.collectAsStateWithLifecycle()
    val window = windowSize()
    if (page == SettingsPage.Layouts) {
        LayoutsPage(nav, layouts, window, settings)
        return
    }
    if (page == SettingsPage.SpareLayouts) {
        SpareLayoutsPage(nav, layouts, window, settings)
        return
    }
    val id = (page as? SettingsPage.Layout)?.id ?: (page as? SettingsPage.LayoutBay)?.id ?: return
    val layout = layouts.find(id) ?: return Gone(nav)
    if (page is SettingsPage.LayoutBay) {
        BayPage(page.edge, layout, layouts.pictureSize(layout, window), nav, settings)
    } else {
        LayoutPage(layout, nav, layouts, window, settings)
    }
}

@Composable
private fun NowMark() = Mark(stringResource(R.string.size_now), tone = MarkTone.Info, glyph = false)

/** Draws the small picture of a setup at a size, with the buttons and the floating keys as they are now. */
@Composable
internal fun rememberPictures(settings: AppSettings): (ScreenSize, LayoutSetup) -> @Composable () -> Unit {
    val easy by settings.easy.collectAsStateWithLifecycle()
    val pad by settings.pad.collectAsStateWithLifecycle()
    return { size, setup -> smallPicture(size, setup, easy.buttons.size, pad) }
}

/** The active layouts, the screen sizes with the layout each shows, and the way to the spare layouts. */
@Composable
private fun LayoutsPage(
    nav: SettingsNav,
    layouts: Layouts,
    window: ScreenSize,
    settings: AppSettings,
) {
    val picture = rememberPictures(settings)
    val onScreen = layouts.layout(window)
    val now = layouts.match(window)
    var picking by remember { mutableStateOf<ScreenSize?>(null) }
    Box(Modifier.fillMaxSize()) {
        PageFrame(stringResource(R.string.size_title), onBack = nav::up) {
            if (layouts.manySpare) {
                // A condition, not a result: it goes when enough of them are deleted, so it has no close button.
                Band(
                    tone = FeedbackTone.Warning,
                    title = stringResource(R.string.layout_many_title, layouts.spare.size),
                    text = stringResource(R.string.layout_many_body),
                )
            }
            PageBandView(nav, SettingsPage.Layouts)
            RowList {
                item { SummaryText(stringResource(R.string.size_note)) }
                item {
                    GroupHeading(
                        stringResource(R.string.layout_active_heading, layouts.active.size, Layouts.MAX_ACTIVE),
                        rule = true,
                    )
                }
                for (layout in layouts.active) {
                    item {
                        ListRow(
                            layout.name,
                            lead = picture(window, layout.setup),
                            detail = usersOf(layouts, layout),
                            end = if (layout == onScreen) ({ NowMark() }) else null,
                            chevron = true,
                        ) { nav.open(SettingsPage.Layout(layout.id)) }
                    }
                }
                item { GroupHeading(stringResource(R.string.layout_sizes_heading), rule = true) }
                for (choice in layouts.sizesAsMet) {
                    item {
                        ListRow(
                            choice.size.name(),
                            nameEnd = if (choice == now) ({ NowMark() }) else null,
                            detail = choice.size.numbers,
                            end = { RowValue(layouts.find(choice.layoutId)?.name.orEmpty()) },
                            held = picking == choice.size,
                        ) { picking = choice.size }
                    }
                }
                item {
                    ListRow(
                        stringResource(R.string.layout_spare),
                        end = {
                            val count = layouts.spare.size
                            RowValue(pluralStringResource(R.plurals.layout_count, count, count))
                        },
                        chevron = true,
                        rule = true,
                    ) { nav.open(SettingsPage.SpareLayouts) }
                }
            }
        }
        layouts.sizes.firstOrNull { it.size == picking }?.let { choice ->
            SizeList(choice, choice == now, layouts, settings) { picking = null }
        }
    }
}

/** The names of the sizes that show [layout], in the order they were met. */
@Composable
private fun usersOf(
    layouts: Layouts,
    layout: Layout,
): String {
    val names = layouts.sizesAsMet.filter { it.layoutId == layout.id }.map { it.size.name() }
    return names.joinToString(" · ").ifEmpty { stringResource(R.string.layout_unused) }
}

/** The active layouts a size can show, each drawn at that size, and Forget. The size of the window, [now], stays. */
@Composable
private fun SizeList(
    choice: SizeChoice,
    now: Boolean,
    layouts: Layouts,
    settings: AppSettings,
    onDismiss: () -> Unit,
) {
    val picture = rememberPictures(settings)
    val window = windowSize()
    ListPopup(
        title = choice.size.named(),
        items =
            layouts.active.map { layout ->
                PopupItem.Action(
                    layout.name,
                    lead = picture(choice.size, layout.setup),
                    current = layout.id == choice.layoutId,
                ) { settings.updateLayouts { it.choose(choice.size, layout.id) } }
            } +
                PopupItem.Action(
                    stringResource(R.string.size_forget),
                    rule = true,
                    enabled = !now,
                    value = if (now) stringResource(R.string.size_remove_now) else null,
                ) { settings.updateLayouts { it.forgotten(choice.size, window) } },
        onDismiss = onDismiss,
    )
}

/** What a layout's page has open. */
private sealed interface LayoutPopup {
    /** Whether the row that moves the layout to the other list opened it. */
    val moves: Boolean get() = this is ToSpare || this is Swap || this is SwapWith

    data object Name : LayoutPopup

    /** The question before the layout becomes spare, when sizes show it. */
    data object ToSpare : LayoutPopup

    /** The active layouts, one of which gives up its place. */
    data object Swap : LayoutPopup

    /** The same question before the active layout [id] gives up its place. */
    data class SwapWith(
        val id: String,
    ) : LayoutPopup

    data object Reset : LayoutPopup

    data object Delete : LayoutPopup
}

/**
 * One layout. Both an active and a spare one can be changed, copied and moved to the other list.
 * The one on screen stays active, and only a spare one can be deleted.
 */
@Composable
private fun LayoutPage(
    layout: Layout,
    nav: SettingsNav,
    layouts: Layouts,
    window: ScreenSize,
    settings: AppSettings,
) {
    val setup = layout.setup
    val size = layouts.pictureSize(layout, window)
    val users = layouts.sizesOf(layout.id).size
    val active = layout in layouts.active
    val onScreen = layout == layouts.layout(window)
    val page = SettingsPage.Layout(layout.id)
    val duplicate = duplicateOf(layout, settings, nav)
    val easy by settings.easy.collectAsStateWithLifecycle()
    var popup by remember { mutableStateOf<LayoutPopup?>(null) }
    val update = { change: (LayoutSetup) -> LayoutSetup -> settings.updateLayouts { it.changed(layout.id, change) } }
    Box(Modifier.fillMaxSize()) {
        PageFrame(layout.name, onBack = nav::up, sub = stringResource(kind(active))) {
            PageBandView(nav, page)
            RowList {
                item { LargePicture(size, setup, settings) }
                if (users > 1) item { SummaryText(pluralStringResource(R.plurals.layout_shared, users, users)) }
                item {
                    ListRow(
                        stringResource(R.string.layout_name),
                        end = { RowValue(layout.name) },
                        rule = true,
                        held = popup == LayoutPopup.Name,
                    ) { popup = LayoutPopup.Name }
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
                        ) { nav.open(SettingsPage.LayoutBay(layout.id, edge)) }
                    }
                }
                item { GroupHeading(stringResource(R.string.size_show_heading), rule = true) }
                item {
                    ListRow(
                        stringResource(R.string.a11y_easy),
                        detail = stringResource(setup.bayOf(BayWidget.Buttons)?.label ?: R.string.size_in_tab_bar),
                        end = { RowSwitch(setup.easy) },
                    ) { update { it.with(easy = !it.easy) } }
                }
                item {
                    ListRow(
                        stringResource(R.string.size_list),
                        detail = stringResource(R.string.size_in_tab_bar),
                        end = { RowSwitch(setup.list) },
                    ) { update { it.with(list = !it.list) } }
                }
                item {
                    val turns = easy.runs(AppAction.ToggleFloatingKeys)
                    ListRow(
                        stringResource(R.string.pad_name),
                        detail = stringResource(if (turns) R.string.size_action_turns else R.string.pad_detail),
                        end = { RowSwitch(setup.pad) },
                    ) { update { it.with(pad = !it.pad) } }
                }
                item {
                    ListRow(
                        stringResource(if (active) R.string.layout_to_spare else R.string.layout_to_active),
                        enabled = !onScreen,
                        reason = stringResource(R.string.layout_to_spare_now),
                        rule = true,
                        held = popup?.moves == true,
                    ) {
                        when {
                            active && users > 0 -> popup = LayoutPopup.ToSpare
                            active -> settings.updateLayouts { it.toSpare(layout.id, window) }
                            layouts.active.size >= Layouts.MAX_ACTIVE -> popup = LayoutPopup.Swap
                            else -> settings.updateLayouts { it.toActive(layout.id, window) }
                        }
                    }
                }
                item {
                    ListRow(
                        stringResource(R.string.layout_duplicate),
                        detail = stringResource(R.string.layout_duplicate_detail),
                        onClick = duplicate,
                    )
                }
                item {
                    ListRow(stringResource(R.string.size_reset), held = popup == LayoutPopup.Reset) {
                        popup = LayoutPopup.Reset
                    }
                }
                item {
                    ListRow(
                        stringResource(R.string.layout_delete),
                        enabled = !active,
                        reason = stringResource(R.string.layout_delete_active),
                        held = popup == LayoutPopup.Delete,
                    ) { popup = LayoutPopup.Delete }
                }
            }
        }
        val close = { popup = null }
        when (val open = popup) {
            LayoutPopup.Name -> {
                RenamePopup(layout, settings, close)
            }

            LayoutPopup.ToSpare -> {
                ToSpareConfirm(layout, layouts, close) { settings.updateLayouts { it.toSpare(layout.id, window) } }
            }

            LayoutPopup.Swap -> {
                SwapList(layouts, window, settings, close) { other ->
                    if (layouts.sizesOf(other.id).isEmpty()) {
                        settings.updateLayouts { it.toActive(layout.id, window, replacing = other.id) }
                    } else {
                        popup = LayoutPopup.SwapWith(other.id)
                    }
                }
            }

            is LayoutPopup.SwapWith -> {
                layouts.find(open.id)?.let { other ->
                    ToSpareConfirm(other, layouts, close) {
                        settings.updateLayouts { it.toActive(layout.id, window, replacing = other.id) }
                    }
                }
            }

            LayoutPopup.Reset -> {
                ResetList(layout, size, settings, close)
            }

            LayoutPopup.Delete -> {
                val below = nav.below
                DeleteConfirm(listOf(layout), close) { band ->
                    nav.up()
                    settings.updateLayouts { it.deleted(setOf(layout.id)) }
                    if (below != null) nav.band(below, band)
                }
            }

            null -> {}
        }
    }
}

private fun kind(active: Boolean): Int = if (active) R.string.layout_is_active else R.string.layout_is_spare

/** Puts a copy of [layout] among the spare ones, and says so on its page. */
@Composable
private fun duplicateOf(
    layout: Layout,
    settings: AppSettings,
    nav: SettingsNav,
): () -> Unit {
    val numbered = numberedName()
    val resources = LocalResources.current
    return {
        var name = ""
        settings.updateLayouts {
            name = it.freeName(layout.name, numbered)
            it.duplicated(layout.id, name)
        }
        val text = resources.getString(R.string.layout_duplicated, name)
        nav.band(SettingsPage.Layout(layout.id), PageBand(FeedbackTone.Success, text))
    }
}

/** The picture of a layout on its page, over the words that say which [size] it is drawn at. */
@Composable
private fun LargePicture(
    size: ScreenSize,
    setup: LayoutSetup,
    settings: AppSettings,
) {
    val easy by settings.easy.collectAsStateWithLifecycle()
    val pad by settings.pad.collectAsStateWithLifecycle()
    Column(
        Modifier.fillMaxWidth().padding(vertical = T.spaceLg, horizontal = T.androidPopupPaddingX),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(T.spaceSm),
    ) {
        ScreenPicture(size, setup, easy.buttons.size, pad, size.named())
        Text(
            stringResource(R.string.layout_shown_for, size.named()),
            style = lineStyle(T.fontSizeCaption, T.textSecondary),
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * The two default layouts, with a check on the one [layout] holds, which changes nothing. A layout has
 * no orientation, so the user says which. Each is the one for [size], the one the page's picture has,
 * turned to that orientation.
 */
@Composable
private fun ResetList(
    layout: Layout,
    size: ScreenSize,
    settings: AppSettings,
    onDismiss: () -> Unit,
) {
    val picture = rememberPictures(settings)
    ListPopup(
        title = stringResource(R.string.size_reset),
        sub = stringResource(R.string.layout_reset_sub),
        items =
            listOf(
                true to R.string.size_defaults_landscape,
                false to R.string.size_defaults_portrait,
            ).map { (landscape, label) ->
                val drawnAt = if (size.landscape == landscape) size else ScreenSize(size.height, size.width)
                val setup = LayoutSetup.defaultFor(landscape, drawnAt.width)
                PopupItem.Action(
                    stringResource(label),
                    lead = picture(drawnAt, setup),
                    current = layout.setup == setup,
                ) { settings.updateLayouts { it.reset(layout.id, setup) } }
            },
        onDismiss = onDismiss,
    )
}

/** What is on [bay], in order. */
@Composable
private fun widgetNames(bay: LayoutBay): String {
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

/** The bay of [edge] in [layout]. Until it has a width, a sidebar has the one for a screen of [size]. */
@Composable
private fun BayPage(
    edge: Edge,
    layout: Layout,
    size: ScreenSize,
    nav: SettingsNav,
    settings: AppSettings,
) {
    val setup = layout.setup
    val bay = setup.bay(edge)
    var popup by remember { mutableStateOf<BayPopup?>(null) }
    val close = { popup = null }
    val update = { change: (LayoutSetup) -> LayoutSetup -> settings.updateLayouts { it.changed(layout.id, change) } }
    Box(Modifier.fillMaxSize()) {
        PageFrame(stringResource(edge.label), onBack = nav::up, sub = layout.name) {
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
                WidthList(setup.width(edge, size.width), close) { step -> update { it.widened(edge, step) } }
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

/** The widths of a sidebar. All can be picked: where one leaves the workspace too little, the bay is drawn narrower. */
@Composable
private fun WidthList(
    width: BayWidth,
    onDismiss: () -> Unit,
    onPick: (BayWidth) -> Unit,
) {
    ListPopup(
        title = stringResource(R.string.bay_width),
        sub = stringResource(R.string.bay_width_drawn),
        items =
            BayWidth.entries.map { step ->
                PopupItem.Action(stringResource(step.label), current = step == width) { onPick(step) }
            },
        onDismiss = onDismiss,
    )
}

/** The widgets, each with the bay it is on now. Picking one puts it last on this bay and takes it off the other. */
@Composable
private fun AddList(
    edge: Edge,
    setup: LayoutSetup,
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
