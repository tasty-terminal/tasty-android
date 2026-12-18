package dev.tasty.android.ui.settings

import android.content.Context
import android.net.Uri
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.LanguageSetting
import dev.tasty.android.settings.SettingsChanges
import dev.tasty.android.settings.SettingsFile
import dev.tasty.android.ui.PageBandView
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.languageLabel
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.FormBar
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.KeyChips
import dev.tasty.android.ui.parts.LineKind
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.Replace
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.RowValue
import dev.tasty.android.ui.remote.displayName
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Settings › Import and export: Export saves every setting to a file the user picks; Import reads
 * one and hands it to [onImported], which shows what it changes. Results are bands over the rows.
 */
@Composable
internal fun TransferPage(
    nav: SettingsNav,
    onImported: (HeldImport) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val page = SettingsPage.Transfer
    val fileName = stringResource(R.string.transfer_file_name)
    val exporter =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val name = nameOf(context, uri) ?: fileName
                val failure =
                    withContext(Dispatchers.IO) {
                        try {
                            val text = currentSettings(context).toJson().toString(2)
                            val out = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException()
                            out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                            null
                        } catch (e: IOException) {
                            e
                        } catch (e: SecurityException) {
                            e
                        }
                    }
                nav.band(
                    page,
                    if (failure == null) {
                        PageBand(FeedbackTone.Success, resources.getString(R.string.transfer_exported, name))
                    } else {
                        PageBand(
                            FeedbackTone.Error,
                            failure.localizedMessage ?: resources.getString(R.string.transfer_unreadable),
                            resources.getString(R.string.transfer_export_failed, name),
                        )
                    },
                )
            }
        }
    val importer =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val name = nameOf(context, uri) ?: uri.lastPathSegment.orEmpty()
                val failed = { why: Int ->
                    nav.band(
                        page,
                        PageBand(
                            FeedbackTone.Error,
                            resources.getString(why),
                            resources.getString(R.string.transfer_import_failed, name),
                        ),
                    )
                }
                val text = withContext(Dispatchers.IO) { readText(context, uri) }
                if (text == null) {
                    failed(R.string.transfer_unreadable)
                    return@launch
                }
                when (val parsed = withContext(Dispatchers.Default) { SettingsFile.parse(text) }) {
                    SettingsFile.Parsed.NotSettings -> {
                        failed(R.string.transfer_not_settings)
                    }

                    is SettingsFile.Parsed.Read -> {
                        nav.band(page, null)
                        onImported(HeldImport(name, parsed.file))
                    }
                }
            }
        }
    PageFrame(stringResource(R.string.settings_transfer), onBack = nav::up) {
        RowList {
            item { PageBandView(nav, page) }
            item {
                ListRow(
                    stringResource(R.string.transfer_export),
                    detail = stringResource(R.string.transfer_export_detail),
                ) { exporter.launch(fileName) }
            }
            item {
                ListRow(
                    stringResource(R.string.transfer_import),
                    detail = stringResource(R.string.transfer_import_detail),
                ) { importer.launch(arrayOf("*/*")) }
            }
        }
    }
}

/**
 * The settings in effect as a file: the saved keys, not a draft, and the SVGs the buttons and the floating
 * keys use.
 */
private fun currentSettings(context: Context): SettingsFile {
    val settings = AppSettings.of(context)
    val easy = settings.easy.value
    val svgs =
        easy.icons.keys
            .mapNotNull { file -> settings.iconBytes(file)?.let { file to it } }
            .toMap()
    return SettingsFile(
        language = LanguageSetting.of(context).current().stored,
        keys = settings.keys.value,
        easy = easy.copy(icons = easy.icons.filterKeys { it in svgs }),
        svgs = svgs,
        pad = settings.pad.value,
    )
}

private fun nameOf(
    context: Context,
    uri: Uri,
): String? = runCatching { displayName(context.contentResolver, uri) }.getOrNull()

/** The text of the file at [uri], or null when it cannot be read or is larger than a settings file can be. */
private fun readText(
    context: Context,
    uri: Uri,
): String? =
    try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(BUFFER)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > MOST_BYTES) return null
            }
            out.toString(Charsets.UTF_8.name())
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

private const val BUFFER = 8192

/** The most a settings file can be: its settings and ten SVGs at their largest, with room. */
private const val MOST_BYTES = 8 * 1024 * 1024

/** A file picked to import: its [name] and what it holds. */
class HeldImport(
    val name: String,
    val file: SettingsFile,
)

/**
 * What an imported file changes, by the Settings page's groups, and Apply. Apply changes them all
 * and goes back to Import and export with a band; Cancel and back change nothing.
 */
@Composable
internal fun ImportPreview(
    held: HeldImport,
    nav: SettingsNav,
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val settings = AppSettings.of(context)
    val language = LanguageSetting.of(context)
    val keys by settings.keys.collectAsStateWithLifecycle()
    val easy by settings.easy.collectAsStateWithLifecycle()
    val pad by settings.pad.collectAsStateWithLifecycle()
    val nowLanguage = language.current()
    val now =
        SettingsFile(
            language = nowLanguage.stored,
            keys = keys,
            easy = easy,
            svgs =
                easy.icons.keys
                    .mapNotNull { f -> settings.iconBytes(f)?.let { f to it } }
                    .toMap(),
            pad = pad,
        )
    // A language the app does not have cannot be chosen, so it is no change.
    val fileLanguage = AppLanguage.fromStored(held.file.language)
    val file = held.file.over(now, if (fileLanguage is AppLanguage.NotFound) now.language else held.file.language)
    val changes = file.changesFrom(now)
    val imported = stringResource(R.string.transfer_imported)
    val apply = {
        if (changes.keys.isNotEmpty()) {
            settings.saveKeys(file.keys)
            settings.keyDraft.value = null
        }
        if (changes.controls) settings.replaceControls(file.easy, file.pad ?: pad, file.svgs)
        nav.up()
        nav.band(SettingsPage.Transfer, PageBand(FeedbackTone.Success, imported))
        // Last, as before Android 13 it makes the activity again.
        if (changes.language && language.choose(AppLanguage.fromStored(file.language))) activity?.recreate()
    }
    PageFrame(
        stringResource(R.string.transfer_preview_title),
        onBack = nav::up,
        sub = held.name,
        bar = {
            FormBar {
                FrameButton(stringResource(R.string.btn_cancel), nav::up)
                FrameButton(stringResource(R.string.btn_apply), apply, primary = true, enabled = changes.count > 0)
            }
        },
    ) {
        if (changes.count == 0) {
            Replace(
                stringResource(R.string.transfer_same_title),
                Modifier.fillMaxSize(),
                tone = FeedbackTone.Empty,
                glyph = TastyIcons.file,
                body = stringResource(R.string.transfer_same_body),
            )
        } else {
            ImportRows(changes, now, file, nowLanguage)
        }
    }
}

@Composable
private fun ImportRows(
    changes: SettingsChanges,
    now: SettingsFile,
    file: SettingsFile,
    nowLanguage: AppLanguage,
) {
    val none = stringResource(R.string.compare_none)
    RowList {
        item {
            SummaryText(pluralStringResource(R.plurals.transfer_preview_summary, changes.count, changes.count))
        }
        var rule = false
        if (changes.language) {
            rule = true
            item { GroupHeading(stringResource(R.string.settings_general)) }
            item {
                ListRow(
                    stringResource(R.string.settings_language),
                    detail = stringResource(R.string.compare_now, languageLabel(nowLanguage)),
                    end = { RowValue(languageLabel(AppLanguage.fromStored(file.language))) },
                )
            }
        }
        if (changes.keys.isNotEmpty()) {
            val headed = rule
            rule = true
            item { GroupHeading(stringResource(R.string.settings_keys), rule = headed) }
            for (action in changes.keys) {
                item {
                    val was = now.keys[action].joinToString(", ") { it.label }
                    ListRow(
                        stringResource(action.label),
                        detail = stringResource(R.string.compare_now, was.ifEmpty { none }),
                        detailKind = if (was.isEmpty()) LineKind.Plain else LineKind.Mono,
                        end = { KeyChips(file.keys[action], none) { stringResource(R.string.keybind_more, it) } },
                    )
                }
            }
        }
        if (changes.controls) {
            val onOff = { on: Boolean -> if (on) R.string.value_on else R.string.value_off }
            item { GroupHeading(stringResource(R.string.settings_accessibility), rule = rule) }
            if (changes.easyOn) {
                item {
                    ListRow(
                        stringResource(R.string.a11y_easy),
                        detail = stringResource(R.string.compare_now, stringResource(onOff(now.easy.on))),
                        end = { RowValue(stringResource(onOff(file.easy.on))) },
                    )
                }
            }
            if (changes.buttons) {
                item {
                    val was = now.easy.buttons.size
                    val next = file.easy.buttons.size
                    ListRow(
                        stringResource(R.string.a11y_buttons),
                        detail =
                            stringResource(
                                R.string.compare_now,
                                pluralStringResource(R.plurals.count_buttons, was, was),
                            ),
                        end = { RowValue(pluralStringResource(R.plurals.count_buttons, next, next)) },
                    )
                }
            }
            val was = now.pad
            val next = file.pad
            if (was != null && next != null) {
                if (changes.padOn) {
                    item {
                        ListRow(
                            stringResource(R.string.pad_name),
                            detail = stringResource(R.string.compare_now, stringResource(onOff(was.on))),
                            end = { RowValue(stringResource(onOff(next.on))) },
                        )
                    }
                }
                if (changes.padKeys) {
                    item {
                        ListRow(
                            stringResource(R.string.pad_layout),
                            detail =
                                stringResource(
                                    R.string.compare_now,
                                    pluralStringResource(R.plurals.count_keys, was.count, was.count),
                                ),
                            end = { RowValue(pluralStringResource(R.plurals.count_keys, next.count, next.count)) },
                        )
                    }
                }
            }
        }
    }
}
