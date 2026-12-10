package dev.tasty.android.ui.remote

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.net.toUri
import dev.tasty.android.AppNet
import dev.tasty.android.net.SshKeys
import dev.tasty.android.ui.InputPopup
import dev.tasty.android.ui.ListPopup
import dev.tasty.android.ui.PopupFrame
import dev.tasty.android.ui.PopupItem
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.parts.FeedbackTone
import dev.tasty.android.ui.parts.FrameButton
import dev.tasty.android.ui.parts.GroupHeading
import dev.tasty.android.ui.parts.LineKind
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.Mark
import dev.tasty.android.ui.parts.MarkTone
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.ProgressBlock
import dev.tasty.android.ui.parts.Replace
import dev.tasty.android.ui.parts.RowButton
import dev.tasty.android.ui.parts.RowList
import dev.tasty.android.ui.parts.TitleAction
import io.github.tasty_terminal.tasty.R
import dev.tasty.android.ui.TastyTokens as T

/** The popups of the Keys page, kept across a recreation of the activity by their names. */
private object KeysPopup {
    const val ADD = "add"
    const val CREATE = "create"
    const val IMPORT = "import"
    const val ROW = "row:"
    const val DELETE = "delete:"
}

/** The most hosts a delete confirmation lists by alias; the rest it counts. */
private const val LISTED_HOSTS = 5

/**
 * The Keys page: the keys the app keeps, shared by every host. Its + creates an Ed25519 key or
 * imports a private key file; a key's More copies its public key line or deletes it. Results
 * show as a band over the list. A delete that stopped after the hosts' references were taken
 * away shows its steps under the list, and Try again does only what is left.
 */
@Composable
fun KeysPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val net = remember(context) { AppNet.of(context) }
    val model = rememberPageModel { KeysPageModel(net, context.applicationContext.contentResolver) }
    val load by model.load.collectAsState()
    val band by model.band.collectAsState()
    val stopBand by model.stopBand.collectAsState()
    val stop by model.stop.collectAsState()
    val busy by model.busy.collectAsState()
    var popup by rememberSaveable { mutableStateOf<String?>(null) }
    // The picked file waits here while its name is asked.
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    var pickedName by rememberSaveable { mutableStateOf("") }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            val name =
                try {
                    displayName(context.contentResolver, uri)
                } catch (_: SecurityException) {
                    model.pickerFailed()
                    return@rememberLauncherForActivityResult
                }
            picked = uri.toString()
            pickedName = keyNameOf(name)
            popup = KeysPopup.IMPORT
        }
    val pick = { picker.launch(arrayOf("*/*")) }
    val add = TitleAction(TastyIcons.plus, stringResource(R.string.keys_add), enabled = !busy) { popup = KeysPopup.ADD }
    Box(Modifier.fillMaxSize()) {
        PageFrame(stringResource(R.string.keys_title), onBack, actions = listOf(add), busy = busy) {
            when (val state = load) {
                is KeysLoad.Loading -> {
                    ProgressBlock(stringResource(R.string.keys_loading))
                }

                is KeysLoad.Failed -> {
                    FeedbackReplace(state.feedback, onAction = { model.reload() })
                }

                is KeysLoad.Loaded -> {
                    if (state.keys.isEmpty() && band == null && stopBand == null && stop == null) {
                        KeysEmpty(onCreate = { popup = KeysPopup.CREATE }, onImport = pick, enabled = !busy)
                    } else {
                        RowList {
                            stopBand?.let { shown ->
                                item(key = "stop-band") {
                                    FeedbackBand(shown.feedback, onAction = { model.act(shown, it) })
                                }
                            }
                            band?.let { shown ->
                                item(key = "band") {
                                    FeedbackBand(
                                        shown.feedback,
                                        onAction = { model.act(shown, it) },
                                        onClose = model::closeBand,
                                    )
                                }
                            }
                            items(state.keys, key = { "key-" + it.name }) { key ->
                                KeyRow(key, popup == KeysPopup.ROW + key.name) { popup = KeysPopup.ROW + key.name }
                            }
                            stop?.let { stopped ->
                                item(key = "steps") { GroupHeading(stringResource(R.string.key_deleting), rule = true) }
                                stepRows("step", KeysPageModel.DELETE_STEPS, stopped.at)
                            }
                        }
                    }
                }
            }
        }
        val keys = (load as? KeysLoad.Loaded)?.keys.orEmpty()
        val close = { popup = null }
        val current = popup
        when {
            current == KeysPopup.ADD -> {
                ListPopup(
                    title = stringResource(R.string.keys_add),
                    items =
                        listOf(
                            PopupItem.Action(stringResource(R.string.keys_create)) { popup = KeysPopup.CREATE },
                            PopupItem.Action(stringResource(R.string.keys_import)) { pick() },
                        ),
                    onDismiss = close,
                )
            }

            current == KeysPopup.CREATE -> {
                KeyNamePopup(
                    R.string.create_key_title,
                    R.string.create_key_ok,
                    "",
                    model::nameBlocked,
                    close,
                    model::create,
                )
            }

            current == KeysPopup.IMPORT -> {
                val uri = picked
                if (uri == null) {
                    LaunchedEffect(current) { popup = null }
                } else {
                    KeyNamePopup(
                        R.string.import_key_title,
                        R.string.import_key_ok,
                        pickedName,
                        model::nameBlocked,
                        close,
                    ) { name ->
                        picked = null
                        model.import(name, uri.toUri())
                    }
                }
            }

            current != null && current.startsWith(KeysPopup.ROW) -> {
                val key = keys.find { it.name == current.removePrefix(KeysPopup.ROW) }
                if (key == null) {
                    LaunchedEffect(current) { popup = null }
                } else {
                    KeyActions(
                        key,
                        onCopy = { if (copy(context, key)) model.copied() },
                        onDelete = {
                            if (key.deleting) model.delete(key.name) else popup = KeysPopup.DELETE + key.name
                        },
                        onDismiss = close,
                    )
                }
            }

            current != null && current.startsWith(KeysPopup.DELETE) -> {
                val key = keys.find { it.name == current.removePrefix(KeysPopup.DELETE) }
                if (key == null) {
                    LaunchedEffect(current) { popup = null }
                } else {
                    DeleteKeyPopup(key, onDelete = { model.delete(key.name) }, onDismiss = close)
                }
            }
        }
    }
}

/** Puts the public key line of [key] on the clipboard; false when there is no line or no clipboard. */
private fun copy(
    context: Context,
    key: KeyEntry,
): Boolean {
    val line = key.publicLine ?: return false
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
    clipboard.setPrimaryClip(ClipData.newPlainText(key.name, line))
    return true
}

/** The name a picked file suggests: its name without the last extension, or empty when the rule refuses that. */
internal fun keyNameOf(fileName: String?): String {
    val name = fileName.orEmpty()
    val dot = name.lastIndexOf('.')
    val stem = if (dot > 0) name.substring(0, dot) else name
    return if (SshKeys.isKeyName(stem)) stem else ""
}

private fun displayName(
    resolver: ContentResolver,
    uri: Uri,
): String? =
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
    }

/** The page's content when no key is stored: the two ways to add one. */
@Composable
private fun KeysEmpty(
    onCreate: () -> Unit,
    onImport: () -> Unit,
    enabled: Boolean,
) {
    Replace(
        title = stringResource(R.string.keys_empty_title),
        tone = FeedbackTone.Empty,
        glyph = TastyIcons.lock,
        body = stringResource(R.string.keys_empty_body),
        actions = {
            FrameButton(stringResource(R.string.keys_create), onCreate, primary = true, enabled = enabled, block = true)
            FrameButton(stringResource(R.string.keys_import), onImport, enabled = enabled, block = true)
        },
    )
}

/**
 * A key row: the lock glyph, the name in mono, then the hosts that use it (the count first, so a
 * cut list still says how many), or that none does. Marks say the key has no public key or is
 * being deleted; the button at the end opens the key's actions.
 */
@Composable
private fun KeyRow(
    key: KeyEntry,
    held: Boolean,
    onMore: () -> Unit,
) {
    val detail =
        if (key.users.isEmpty()) {
            stringResource(R.string.key_unused)
        } else {
            val count = key.users.size
            pluralStringResource(R.plurals.key_used_by_hosts, count, count, key.users.joinToString(", "))
        }
    val noPublic = stringResource(R.string.key_no_public)
    val deleting = stringResource(R.string.key_deleting)
    val end: (@Composable RowScope.() -> Unit)? =
        if (key.publicLine == null || key.deleting) {
            {
                // Two marks share the end: each is cut at its share when both do not fit.
                if (key.publicLine == null) Mark(noPublic, Modifier.weight(1f, fill = false))
                if (key.deleting) Mark(deleting, Modifier.weight(1f, fill = false), tone = MarkTone.Warning)
            }
        } else {
            null
        }
    ListRow(
        name = key.name,
        icon = TastyIcons.lock,
        nameKind = LineKind.Mono,
        detail = detail,
        end = end,
        held = held,
        button = { RowButton(TastyIcons.more, stringResource(R.string.key_more, key.name), onClick = onMore) },
    )
}

/** A key's actions: copy its public key line, and delete it, or finish deleting it. */
@Composable
private fun KeyActions(
    key: KeyEntry,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val delete = if (key.deleting) R.string.key_finish_delete else R.string.key_delete
    ListPopup(
        title = key.name,
        items =
            listOf(
                PopupItem.Action(
                    stringResource(R.string.key_copy_public),
                    enabled = key.publicLine != null && !key.deleting,
                    onClick = onCopy,
                ),
                PopupItem.Action(stringResource(delete)) { onDelete() },
            ),
        onDismiss = onDismiss,
    )
}

/**
 * Asks for a key name: the store's rule says why a name is refused, and so does a name [blocked]
 * by a delete that has not ended. The keyboard does not correct it.
 */
@Composable
private fun KeyNamePopup(
    title: Int,
    confirm: Int,
    initial: String,
    blocked: (String) -> Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val rule = stringResource(R.string.fail_key_name)
    val resources = LocalResources.current
    InputPopup(
        title = stringResource(title),
        initial = initial,
        placeholder = stringResource(R.string.create_key_hint),
        confirmLabel = stringResource(confirm),
        cancelLabel = stringResource(R.string.cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        refusal = { name ->
            when {
                !SshKeys.isKeyName(name) -> rule

                // A key under a name whose delete has not ended would be that delete's to finish.
                blocked(name) -> resources.getString(R.string.key_blocked_deleting_band, name)

                else -> null
            }
        },
        literal = true,
    )
}

/** Asks before the key is deleted, with the hosts that stop using it: five by alias, then how many more. */
@Composable
private fun DeleteKeyPopup(
    key: KeyEntry,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    PopupFrame(stringResource(R.string.delete_key_title), onDismiss) { room ->
        PopupBody(room) {
            if (key.users.isEmpty()) {
                BodyText(stringResource(R.string.delete_key_body_unused, key.name))
            } else {
                BodyText(stringResource(R.string.delete_key_body_used, key.name))
                Column {
                    key.users.take(LISTED_HOSTS).forEach { alias ->
                        Text(
                            alias,
                            color = T.textSecondary,
                            fontSize = T.androidPopupFontSize,
                            fontFamily = T.fontMono,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val more = key.users.size - LISTED_HOSTS
                    if (more > 0) {
                        Text(
                            pluralStringResource(R.plurals.delete_key_more, more, more),
                            color = T.textSecondary,
                            fontSize = T.androidPopupFontSize,
                        )
                    }
                }
            }
        }
        PopupActions(
            stringResource(R.string.cancel) to onDismiss,
            stringResource(R.string.delete_key_ok) to {
                onDismiss()
                onDelete()
            },
        )
    }
}
