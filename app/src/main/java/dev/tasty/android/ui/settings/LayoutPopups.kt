package dev.tasty.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.Layout
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.ScreenSize
import dev.tasty.android.ui.InputPopup
import dev.tasty.android.ui.ListPopup
import dev.tasty.android.ui.PopupAction
import dev.tasty.android.ui.PopupButtons
import dev.tasty.android.ui.PopupFrame
import dev.tasty.android.ui.PopupItem
import dev.tasty.android.ui.ScrollingWhole
import dev.tasty.android.ui.named
import dev.tasty.android.ui.part
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import dev.tasty.android.ui.TastyTokens as T

/** Asks for the name of [layout]. Two layouts may have one name. */
@Composable
internal fun RenamePopup(
    layout: Layout,
    settings: AppSettings,
    onDismiss: () -> Unit,
) {
    val most = Layouts.MAX_NAME
    val tooLong = pluralStringResource(R.plurals.name_too_long, most, most)
    InputPopup(
        title = stringResource(R.string.layout_rename),
        initial = layout.name,
        placeholder = stringResource(R.string.layout_name),
        confirmLabel = stringResource(R.string.btn_save),
        cancelLabel = stringResource(R.string.btn_cancel),
        onConfirm = { name -> settings.updateLayouts { it.renamed(layout.id, name) } },
        onDismiss = onDismiss,
        refusal = { name -> tooLong.takeIf { Layouts.lengthOf(name.trim()) > most } },
        blankReason = stringResource(R.string.layout_name_empty),
    )
}

/** Asks before [layout] becomes spare, and names the sizes that show it: they are asked about again. */
@Composable
internal fun ToSpareConfirm(
    layout: Layout,
    layouts: Layouts,
    onDismiss: () -> Unit,
    onOk: () -> Unit,
) {
    ListConfirm(
        title = stringResource(R.string.layout_to_spare_title, layout.name),
        body = stringResource(R.string.layout_to_spare_body),
        names = layouts.sizesAsMet.filter { it.layoutId == layout.id }.map { it.size.named() },
        ok = stringResource(R.string.layout_to_spare),
        onDismiss = onDismiss,
        onOk = onOk,
    )
}

/** Asks before the spare [layouts] are deleted. [onOk] gets the band that says so afterwards. */
@Composable
internal fun DeleteConfirm(
    layouts: List<Layout>,
    onDismiss: () -> Unit,
    onOk: (PageBand) -> Unit,
) {
    val count = layouts.size
    val resources = LocalResources.current
    val more = count - NAMED
    ListConfirm(
        title = pluralStringResource(R.plurals.layout_delete_title, count, count),
        body = stringResource(R.string.layout_delete_body),
        names =
            layouts.take(NAMED).map { it.name } +
                if (more > 0) listOf(pluralStringResource(R.plurals.delete_key_more, more, more)) else emptyList(),
        ok = stringResource(R.string.layout_delete),
        onDismiss = onDismiss,
        onOk = {
            onOk(PageBand(FeedbackTone.Success, resources.getQuantityString(R.plurals.layout_deleted, count, count)))
        },
    )
}

/** The most layouts the question before a delete names. */
private const val NAMED = 3

/** The active layouts, one of which becomes spare for another to take its place. The one on screen cannot. */
@Composable
internal fun SwapList(
    layouts: Layouts,
    window: ScreenSize,
    settings: AppSettings,
    onDismiss: () -> Unit,
    onPick: (Layout) -> Unit,
) {
    val picture = rememberPictures(settings)
    val onScreen = layouts.layout(window)
    ListPopup(
        title = stringResource(R.string.layout_swap_title, Layouts.MAX_ACTIVE),
        sub = stringResource(R.string.layout_swap_sub),
        items =
            layouts.active.map { layout ->
                val users = layouts.sizesOf(layout.id).size
                PopupItem.Action(
                    layout.name,
                    enabled = layout != onScreen,
                    lead = picture(window, layout.setup),
                    value =
                        when {
                            layout == onScreen -> stringResource(R.string.size_remove_now)
                            users > 0 -> pluralStringResource(R.plurals.layout_uses, users, users)
                            else -> null
                        },
                ) { onPick(layout) }
            },
        onDismiss = onDismiss,
    )
}

/**
 * A question over a page with a list of [names] under its words. In an area too short for it the
 * words, the names and the buttons scroll as one under the title.
 */
@Composable
private fun ListConfirm(
    title: String,
    body: String,
    names: List<String>,
    ok: String,
    onDismiss: () -> Unit,
    onOk: () -> Unit,
) {
    PopupFrame(title, onDismiss) {
        ScrollingWhole { parts ->
            Column(
                Modifier.padding(
                    start = T.androidPopupPaddingX,
                    end = T.androidPopupPaddingX,
                    top = T.androidPopupPaddingX,
                ),
                verticalArrangement = Arrangement.spacedBy(T.spaceSm),
            ) {
                parts.Words(body, T.textPrimary, T.fontSizeBody, T.lineHeightUi)
                Column {
                    names.forEachIndexed { index, name ->
                        parts.Words(name, T.textSecondary, T.fontSizeBody, T.lineHeightUi, key = index)
                    }
                }
            }
            PopupButtons(
                listOf(
                    PopupAction(stringResource(R.string.btn_cancel), primary = false, onClick = onDismiss),
                    PopupAction(ok, primary = true) {
                        onDismiss()
                        onOk()
                    },
                ),
                part = { Modifier.part(parts, it) },
            )
        }
    }
}
