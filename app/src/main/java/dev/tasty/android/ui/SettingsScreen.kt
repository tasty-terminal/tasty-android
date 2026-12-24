package dev.tasty.android.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.LanguageSetting
import dev.tasty.android.ui.parts.Band
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.Mark
import dev.tasty.android.ui.parts.MarkTone
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.RowValue
import dev.tasty.android.ui.settings.ButtonsPages
import dev.tasty.android.ui.settings.FloatingKeysPages
import dev.tasty.android.ui.settings.HeldImport
import dev.tasty.android.ui.settings.ImportPreview
import dev.tasty.android.ui.settings.KeysPages
import dev.tasty.android.ui.settings.LayoutsPages
import dev.tasty.android.ui.settings.PageBand
import dev.tasty.android.ui.settings.SettingsNav
import dev.tasty.android.ui.settings.SettingsPage
import dev.tasty.android.ui.settings.TransferPage
import io.github.tasty_terminal.tasty.R

/**
 * Settings: a list of pages, each a list. A row that opens a page goes one step down; each page's
 * back button and the system back go one step up, and from the first page close Settings. It
 * covers the area it is placed in. The pages open are kept when the activity is made again, as it
 * is when the language changes.
 */
@Composable
fun SettingsScreen(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var stack by rememberSaveable(stateSaver = STACK_SAVER) { mutableStateOf(listOf<SettingsPage>(SettingsPage.Root)) }
    val bands = remember { mutableStateMapOf<String, PageBand>() }
    val nav = SettingsNav(stack, { stack = it }, bands, onClose)
    var imported by remember { mutableStateOf<HeldImport?>(null) }
    Box(modifier.fillMaxSize()) {
        when (val page = nav.page) {
            SettingsPage.Root -> {
                RootPage(nav)
            }

            SettingsPage.General -> {
                GeneralPage(nav)
            }

            SettingsPage.Accessibility -> {
                AccessibilityPage(nav)
            }

            SettingsPage.Layouts,
            SettingsPage.SpareLayouts,
            is SettingsPage.Layout,
            is SettingsPage.LayoutBay,
            -> {
                LayoutsPages(page, nav)
            }

            SettingsPage.Keys,
            is SettingsPage.KeysGroup,
            is SettingsPage.KeysAction,
            is SettingsPage.KeysPreset,
            -> {
                KeysPages(page, nav)
            }

            SettingsPage.Buttons,
            is SettingsPage.Entry,
            is SettingsPage.Menu,
            is SettingsPage.Icon,
            -> {
                ButtonsPages(page, nav)
            }

            SettingsPage.Pad,
            is SettingsPage.PadCell,
            is SettingsPage.PadKeyPick,
            is SettingsPage.PadIcon,
            -> {
                FloatingKeysPages(page, nav)
            }

            SettingsPage.Transfer -> {
                TransferPage(nav) {
                    imported = it
                    nav.open(SettingsPage.Import)
                }
            }

            SettingsPage.Import -> {
                val held = imported
                if (held == null) {
                    // The file is not kept when the activity is made again: back to where it was picked.
                    LaunchedEffect(Unit) { nav.up() }
                } else {
                    ImportPreview(held, nav)
                }
            }
        }
    }
}

/** The result band of [page], with its close button, when it has one. */
@Composable
internal fun PageBandView(
    nav: SettingsNav,
    page: SettingsPage,
) {
    val band = nav.bandOf(page) ?: return
    Band(tone = band.tone, title = band.title, text = band.text, onClose = { nav.band(page, null) })
}

@Composable
private fun RootPage(nav: SettingsNav) {
    val layouts by AppSettings.of(LocalContext.current).layouts.collectAsStateWithLifecycle()
    val spare = layouts.spare.size
    PageFrame(stringResource(R.string.settings_title), onBack = nav::up) {
        RowList {
            item {
                ListRow(
                    stringResource(R.string.settings_general),
                    chevron = true,
                ) { nav.open(SettingsPage.General) }
            }
            item {
                ListRow(
                    stringResource(R.string.size_title),
                    end =
                        if (layouts.manySpare) {
                            { Mark(stringResource(R.string.layout_many_mark, spare), tone = MarkTone.Warning) }
                        } else {
                            null
                        },
                    chevron = true,
                ) { nav.open(SettingsPage.Layouts) }
            }
            item { ListRow(stringResource(R.string.settings_keys), chevron = true) { nav.open(SettingsPage.Keys) } }
            item {
                ListRow(stringResource(R.string.settings_accessibility), chevron = true) {
                    nav.open(SettingsPage.Accessibility)
                }
            }
            item {
                ListRow(stringResource(R.string.settings_transfer), chevron = true, rule = true) {
                    nav.open(SettingsPage.Transfer)
                }
            }
        }
    }
}

/**
 * General: the app language. A row that picks one of several opens its list popup over the page.
 * The page owns that popup, so going back closes the list first and the page after.
 */
@Composable
private fun GeneralPage(nav: SettingsNav) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val setting = remember(context) { LanguageSetting.of(context) }
    var language by remember { mutableStateOf(setting.current()) }
    // The system's own app language screen changes the same value, so it is read again each time
    // the page comes back to the front.
    LifecycleResumeEffect(setting) {
        language = setting.current()
        onPauseOrDispose {}
    }
    var picking by remember { mutableStateOf(false) }
    val choose = { choice: AppLanguage ->
        // A choice applies at once: before Android 13 by making the activity again, from 13 on
        // the system does that. Choosing what is set changes nothing.
        if (setting.choose(choice)) activity?.recreate()
        language = setting.current()
    }
    val name = stringResource(R.string.settings_language)
    // The end shows what is stored. When that does not say which language the screen is in, the
    // detail line does.
    val detail =
        if (language is AppLanguage.Listed) {
            null
        } else {
            stringResource(R.string.settings_language_using, stringResource(AppLanguage.onScreen(context).label))
        }
    val value = languageLabel(language)
    Box(Modifier.fillMaxSize()) {
        PageFrame(stringResource(R.string.settings_general), onBack = nav::up) {
            RowList {
                item {
                    ListRow(
                        name = name,
                        detail = detail,
                        end = { RowValue(value) },
                        // The row keeps its pressed ground under the list it opened.
                        held = picking,
                        onClick = { picking = true },
                    )
                }
            }
        }
        if (picking) {
            ListPopup(
                title = stringResource(R.string.settings_language_popup_title),
                items = languageItems(language, choose),
                onDismiss = { picking = false },
            )
        }
    }
}

/**
 * Accessibility: what the Easy controls buttons and the floating keys are, the same in every layout.
 * Whether they show is set in each layout, so the last row leads to the layouts.
 */
@Composable
private fun AccessibilityPage(nav: SettingsNav) {
    val settings = AppSettings.of(LocalContext.current)
    val easy by settings.easy.collectAsStateWithLifecycle()
    val pad by settings.pad.collectAsStateWithLifecycle()
    PageFrame(stringResource(R.string.settings_accessibility), onBack = nav::up) {
        RowList {
            item { GroupHeading(stringResource(R.string.a11y_easy)) }
            item {
                ListRow(
                    name = stringResource(R.string.a11y_buttons),
                    end = {
                        RowValue(
                            pluralStringResource(R.plurals.count_buttons, easy.buttons.size, easy.buttons.size),
                        )
                    },
                    chevron = true,
                    onClick = { nav.open(SettingsPage.Buttons) },
                )
            }
            item { GroupHeading(stringResource(R.string.pad_name), rule = true) }
            item {
                ListRow(
                    name = stringResource(R.string.pad_layout),
                    end = { RowValue(pluralStringResource(R.plurals.count_keys, pad.count, pad.count)) },
                    chevron = true,
                    onClick = { nav.open(SettingsPage.Pad) },
                )
            }
            item {
                ListRow(
                    name = stringResource(R.string.size_where),
                    detail = stringResource(R.string.size_where_detail),
                    chevron = true,
                    rule = true,
                    onClick = { nav.open(SettingsPage.Layouts) },
                )
            }
        }
    }
}

/**
 * The rows of the Language list: follow the device, then the languages by tag. A stored value that
 * is none of them is a last row in a group of its own. The check is on what is stored.
 */
@Composable
private fun languageItems(
    stored: AppLanguage,
    choose: (AppLanguage) -> Unit,
): List<PopupItem> {
    val choices = listOf(AppLanguage.Device) + AppLanguage.Listed.entries
    val items =
        choices.map { choice ->
            PopupItem.Action(languageLabel(choice), current = choice == stored) { choose(choice) }
        }
    if (stored !is AppLanguage.NotFound) return items
    return items + PopupItem.Action(languageLabel(stored), current = true, rule = true) { choose(stored) }
}

/** A choice as the row's end and the list show it. */
@Composable
internal fun languageLabel(language: AppLanguage): String =
    when (language) {
        AppLanguage.Device -> stringResource(R.string.settings_language_system)
        is AppLanguage.Listed -> stringResource(language.label)
        is AppLanguage.NotFound -> stringResource(R.string.settings_language_missing, language.value)
    }

/** The stack of pages, kept by their keys; a page that cannot be made again ends the stack there. */
private val STACK_SAVER =
    listSaver<List<SettingsPage>, String>(
        save = { stack -> stack.map { it.key } },
        restore = { keys ->
            keys
                .map(SettingsPage::of)
                .takeWhile { it != null }
                .filterNotNull()
                .ifEmpty { listOf(SettingsPage.Root) }
        },
    )
