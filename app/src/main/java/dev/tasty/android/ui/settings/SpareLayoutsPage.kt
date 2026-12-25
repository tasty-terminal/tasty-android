package dev.tasty.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.Layout
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.ScreenSize
import dev.tasty.android.ui.PageBandView
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.FormBar
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.Replace
import dev.tasty.android.ui.parts.RowCheck
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.TitleAction
import io.github.tasty_terminal.tasty.R
import dev.tasty.android.ui.TastyTokens as T

/**
 * The spare layouts, the newest first. The button in the title row starts selecting: the rows get
 * check boxes and the ones that are on can be deleted at once. Going back while selecting only ends
 * that. What is selected stays when the activity is made again.
 */
@Composable
internal fun SpareLayoutsPage(
    nav: SettingsNav,
    layouts: Layouts,
    window: ScreenSize,
    settings: AppSettings,
) {
    val spare = layouts.spare
    var saved by rememberSaveable { mutableStateOf<Array<String>?>(null) }
    val ids = saved?.toSet()
    // The layouts that are on, or null while nothing is being selected.
    val picked = ids?.let { on -> spare.filter { it.id in on } }
    var deleting by remember { mutableStateOf(false) }
    val pick = { layoutIds: Collection<String>? -> saved = layoutIds?.toTypedArray() }
    Box(Modifier.fillMaxSize()) {
        PageFrame(
            title(picked),
            onBack = { if (picked == null) nav.up() else pick(null) },
            sub =
                if (picked == null && spare.isNotEmpty()) {
                    pluralStringResource(R.plurals.layout_count, spare.size, spare.size)
                } else {
                    null
                },
            actions =
                if (picked == null) {
                    listOf(
                        TitleAction(
                            TastyIcons.trash,
                            stringResource(R.string.layout_pick),
                            enabled = spare.isNotEmpty(),
                        ) {
                            nav.band(SettingsPage.SpareLayouts, null)
                            pick(emptyList())
                        },
                    )
                } else {
                    emptyList()
                },
            bar = picked?.let { { PickBar(it.isNotEmpty(), onCancel = { pick(null) }) { deleting = true } } },
        ) {
            PageBandView(nav, SettingsPage.SpareLayouts)
            if (spare.isEmpty()) {
                Replace(
                    stringResource(R.string.layout_none_title),
                    tone = FeedbackTone.Empty,
                    glyph = TastyIcons.layoutGrid,
                    body = stringResource(R.string.layout_none_body),
                )
            } else {
                SpareRows(spare, picked, window, settings, nav, pick)
            }
        }
        if (deleting && !picked.isNullOrEmpty()) {
            DeleteConfirm(picked, onDismiss = { deleting = false }) { band ->
                settings.updateLayouts { all -> all.deleted(picked.map { it.id }.toSet()) }
                pick(null)
                nav.band(SettingsPage.SpareLayouts, band)
            }
        }
    }
}

@Composable
private fun title(picked: List<Layout>?): String =
    when {
        picked == null -> stringResource(R.string.layout_spare)
        picked.isEmpty() -> stringResource(R.string.layout_pick)
        else -> pluralStringResource(R.plurals.layout_picked, picked.size, picked.size)
    }

/** The bar while layouts are being selected. */
@Composable
private fun PickBar(
    any: Boolean,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    FormBar {
        FrameButton(stringResource(R.string.btn_cancel), onClick = onCancel)
        FrameButton(stringResource(R.string.layout_delete), onClick = onDelete, primary = true, enabled = any)
    }
}

/** The rows of the [spare] layouts, with check boxes while [picked] is not null. */
@Composable
private fun SpareRows(
    spare: List<Layout>,
    picked: List<Layout>?,
    window: ScreenSize,
    settings: AppSettings,
    nav: SettingsNav,
    pick: (Collection<String>) -> Unit,
) {
    val picture = rememberPictures(settings)
    RowList {
        if (picked != null) {
            item {
                val all = picked.size == spare.size
                ListRow(stringResource(R.string.layout_pick_all), checked = all) {
                    pick(if (all) emptyList() else spare.map { it.id })
                }
            }
        }
        items(spare.size) { index ->
            val layout = spare[index]
            val on = picked?.contains(layout)
            val small = picture(window, layout.setup)
            ListRow(
                layout.name,
                lead =
                    if (on == null) {
                        small
                    } else {
                        {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(T.spaceMd),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RowCheck(on)
                                small()
                            }
                        }
                    },
                detail = baysOf(layout.setup),
                chevron = on == null,
                checked = on,
                rule = on != null && index == 0,
            ) {
                if (picked == null) {
                    nav.open(SettingsPage.Layout(layout.id))
                } else {
                    val ids = picked.map { it.id }
                    pick(if (on == true) ids - layout.id else ids + layout.id)
                }
            }
        }
    }
}

/** The bays of [setup] that are on, in a few words. */
@Composable
internal fun baysOf(setup: LayoutSetup): String {
    val names = Edge.entries.filter { setup.bay(it).on }.map { stringResource(it.label) }
    return names.joinToString(" · ").ifEmpty { stringResource(R.string.layout_no_bars) }
}
