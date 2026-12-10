package dev.tasty.android.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.LanguageSetting
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.RowValue
import io.github.tasty_terminal.tasty.R

/**
 * The Settings page: groups of settings under headings, each setting a row that shows what is set
 * now. It covers the area it is placed in; the back button and going back close it.
 *
 * A row that picks one of several opens its list popup over the page. The page owns that popup,
 * so going back closes the list first and the page after.
 */
@Composable
fun SettingsScreen(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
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
    val heading = stringResource(R.string.settings_general_heading)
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
    Box(modifier.fillMaxSize()) {
        PageFrame(stringResource(R.string.settings_title), onBack = onClose) {
            RowList {
                item { GroupHeading(heading) }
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
private fun languageLabel(language: AppLanguage): String =
    when (language) {
        AppLanguage.Device -> stringResource(R.string.settings_language_system)
        is AppLanguage.Listed -> stringResource(language.label)
        is AppLanguage.NotFound -> stringResource(R.string.settings_language_missing, language.value)
    }
