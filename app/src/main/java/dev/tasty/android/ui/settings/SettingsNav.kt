package dev.tasty.android.ui.settings

import android.content.Context
import android.hardware.input.InputManager
import android.view.InputDevice
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.platform.LocalContext
import dev.tasty.android.settings.ActionGroup
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.Preset
import dev.tasty.android.ui.parts.FeedbackTone

/** A page under Settings. [key] names it in the saved stack of pages. */
sealed interface SettingsPage {
    val key: String

    data object Root : SettingsPage {
        override val key = "root"
    }

    data object General : SettingsPage {
        override val key = "general"
    }

    data object Keys : SettingsPage {
        override val key = "keys"
    }

    data class KeysGroup(
        val group: ActionGroup,
    ) : SettingsPage {
        override val key = "keys-group:${group.name}"
    }

    data class KeysAction(
        val action: AppAction,
    ) : SettingsPage {
        override val key = "keys-action:${action.id}"
    }

    data class KeysPreset(
        val preset: Preset,
    ) : SettingsPage {
        override val key = "keys-preset:${preset.name}"
    }

    data object Accessibility : SettingsPage {
        override val key = "a11y"
    }

    data object Buttons : SettingsPage {
        override val key = "buttons"
    }

    /** The page of the button or item at [path]. */
    data class Entry(
        val path: List<Int>,
    ) : SettingsPage {
        override val key = "entry:${path.joinToString(".")}"
    }

    /** The page of the menu at [path]: its description and items. */
    data class Menu(
        val path: List<Int>,
    ) : SettingsPage {
        override val key = "menu:${path.joinToString(".")}"
    }

    /** The Icon page of the button at [path]. */
    data class Icon(
        val path: List<Int>,
    ) : SettingsPage {
        override val key = "icon:${path.joinToString(".")}"
    }

    /** The floating keys' size and keys. */
    data object Pad : SettingsPage {
        override val key = "pad"
    }

    /** The page of the floating key at [row] and [col], from 0. */
    data class PadCell(
        val row: Int,
        val col: Int,
    ) : SettingsPage {
        override val key = "pad-cell:$row.$col"
    }

    /** The page that picks the key of the cell at [row] and [col]. */
    data class PadKeyPick(
        val row: Int,
        val col: Int,
    ) : SettingsPage {
        override val key = "pad-key:$row.$col"
    }

    /** The Icon page of the floating key at [row] and [col]. */
    data class PadIcon(
        val row: Int,
        val col: Int,
    ) : SettingsPage {
        override val key = "pad-icon:$row.$col"
    }

    /** The layouts, and the one each screen size shows. */
    data object Layouts : SettingsPage {
        override val key = "layouts"
    }

    /** The spare layouts. */
    data object SpareLayouts : SettingsPage {
        override val key = "spare-layouts"
    }

    /** The page of the active or spare layout with [id]. */
    data class Layout(
        val id: String,
    ) : SettingsPage {
        override val key = "layout:$id"
    }

    /** The page of the bay of [edge] in the layout with [id]. */
    data class LayoutBay(
        val id: String,
        val edge: Edge,
    ) : SettingsPage {
        override val key = "layout-bay:$id.${edge.id}"
    }

    data object Transfer : SettingsPage {
        override val key = "transfer"
    }

    /** What goes to a file. */
    data object Export : SettingsPage {
        override val key = "export"
    }

    /** What an import changes. The process holds the content, so without it the page shows [Transfer]. */
    data object Import : SettingsPage {
        override val key = "import"
    }

    /** What one section of the import changes. */
    data class ImportChanges(
        val section: ExportedSection,
    ) : SettingsPage {
        override val key = "import-changes:${section.id}"
    }

    /** The sections of the import that Android does not use. */
    data object ImportUnused : SettingsPage {
        override val key = "import-unused"
    }

    companion object {
        /** The page saved as [key], or null for one that cannot be made again. */
        fun of(key: String): SettingsPage? {
            val name = key.substringBefore(':')
            val arg = key.substringAfter(':', "")
            val path = { arg.split('.').mapNotNull(String::toIntOrNull).takeIf { it.isNotEmpty() } }
            return when (name) {
                "root" -> Root
                "general" -> General
                "keys" -> Keys
                "keys-group" -> ActionGroup.entries.firstOrNull { it.name == arg }?.let(::KeysGroup)
                "keys-action" -> AppAction.of(arg)?.let(::KeysAction)
                "keys-preset" -> Preset.entries.firstOrNull { it.name == arg }?.let(::KeysPreset)
                "a11y" -> Accessibility
                "buttons" -> Buttons
                "entry" -> path()?.let(::Entry)
                "menu" -> path()?.let(::Menu)
                "icon" -> path()?.let(::Icon)
                "pad" -> Pad
                "pad-cell" -> cell(path(), ::PadCell)
                "pad-key" -> cell(path(), ::PadKeyPick)
                "pad-icon" -> cell(path(), ::PadIcon)
                "layouts" -> Layouts
                "spare-layouts" -> SpareLayouts
                "layout" -> Layout(arg)
                "layout-bay" -> layoutBay(arg)
                "transfer" -> Transfer
                "export" -> Export
                "import" -> Import
                "import-changes" -> ExportedSection.entries.firstOrNull { it.id == arg }?.let(::ImportChanges)
                "import-unused" -> ImportUnused
                else -> null
            }
        }

        private fun layoutBay(arg: String): SettingsPage? =
            Edge.of(arg.substringAfterLast('.'))?.let { LayoutBay(arg.substringBeforeLast('.'), it) }

        private fun cell(
            path: List<Int>?,
            page: (Int, Int) -> SettingsPage,
        ): SettingsPage? = path?.takeIf { it.size == 2 }?.let { (row, col) -> page(row, col) }
    }
}

/** A result shown as a band over the rows of the page where it happened. */
data class PageBand(
    val tone: FeedbackTone,
    val text: String,
    val title: String? = null,
)

/** What every Settings page reads: the way between pages and the bands of results. */
class SettingsNav(
    private val stack: List<SettingsPage>,
    private val setStack: (List<SettingsPage>) -> Unit,
    private val bands: SnapshotStateMap<String, PageBand>,
    /** Closes Settings. */
    val close: () -> Unit,
) {
    val page: SettingsPage get() = stack.last()

    /** The page that going up shows; null on the first page. */
    val below: SettingsPage? get() = stack.getOrNull(stack.size - 2)

    fun open(page: SettingsPage) = setStack(stack + page)

    /** Shows [page] in place of the one open. */
    fun replace(page: SettingsPage) = setStack(stack.dropLast(1) + page)

    /** One page up; from the first page, closes Settings. */
    fun up() = if (stack.size > 1) setStack(stack.dropLast(1)) else close()

    /** Up to [page] when it is in the stack. */
    fun upTo(page: SettingsPage) {
        val at = stack.lastIndexOf(page)
        if (at >= 0) setStack(stack.take(at + 1))
    }

    /** Shows [band] on [page], in place of the one there; null takes it away. */
    fun band(
        page: SettingsPage,
        band: PageBand?,
    ) {
        if (band == null) bands.remove(page.key) else bands[page.key] = band
    }

    fun bandOf(page: SettingsPage): PageBand? = bands[page.key]
}

/** Whether a hardware keyboard is connected, kept up to date while the caller is on screen. */
@Composable
fun rememberKeyboardConnected(): Boolean {
    val context = LocalContext.current
    var connected by remember { mutableStateOf(keyboardConnected(context)) }
    DisposableEffect(context) {
        val manager = context.getSystemService(InputManager::class.java)
        val listener =
            object : InputManager.InputDeviceListener {
                override fun onInputDeviceAdded(deviceId: Int) {
                    connected = keyboardConnected(context)
                }

                override fun onInputDeviceRemoved(deviceId: Int) {
                    connected = keyboardConnected(context)
                }

                override fun onInputDeviceChanged(deviceId: Int) {
                    connected = keyboardConnected(context)
                }
            }
        manager?.registerInputDeviceListener(listener, null)
        connected = keyboardConnected(context)
        onDispose { manager?.unregisterInputDeviceListener(listener) }
    }
    return connected
}

/** Whether a keyboard with letter keys, not a virtual one, is connected. */
private fun keyboardConnected(context: Context): Boolean {
    val manager = context.getSystemService(InputManager::class.java) ?: return false
    return manager.inputDeviceIds.any { id ->
        val device = manager.getInputDevice(id) ?: return@any false
        !device.isVirtual &&
            device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC &&
            device.sources and InputDevice.SOURCE_KEYBOARD == InputDevice.SOURCE_KEYBOARD
    }
}
