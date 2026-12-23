package dev.tasty.android.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * The settings of the app process that the user changes on the Settings pages, other than the
 * language ([LanguageSetting]): the keys ([keys]), Easy controls ([easy]), the floating keys
 * ([pad]), what each screen size shows ([sizes]) and the layouts ([layouts]). Each is kept in the
 * app's preferences as JSON ([SettingsJson]) and read once, when the process makes this object.
 * The SVGs the user added are files in the app's own storage, one per icon.
 *
 * Every change of a value or an icon file holds one lock, so what is stored is always what is in
 * effect, whichever threads make the changes.
 */
class AppSettings internal constructor(
    private val prefs: SharedPreferences,
    /** The folder of the user's SVGs. */
    val iconFolder: File,
) {
    private val lock = Any()

    private val savedKeys = MutableStateFlow(readKeys())
    private val easyControls = MutableStateFlow(readEasy())
    private val floatingKeys = MutableStateFlow(readPad())
    private val screenSizes =
        MutableStateFlow(read(SettingsKey.ScreenSizes) { SettingsJson.sizes(it) } ?: ScreenSizes(first = setupBefore()))

    private val allLayouts = MutableStateFlow(readLayouts())

    init {
        // Kept at once: the next change of the buttons or the keys writes them without the switch it is read from.
        if (!has(SettingsKey.ScreenSizes)) updateSizes { it }
    }

    /** The keys in effect. */
    val keys: StateFlow<Keybindings> = savedKeys.asStateFlow()

    /**
     * The edits of the Keybindings pages that are not saved yet, or null when there are none. It
     * lasts as long as the process: what is not saved when the app ends is gone, as on the desktop.
     */
    val keyDraft = MutableStateFlow<Keybindings?>(null)

    /** Easy controls as they are now. */
    val easy: StateFlow<EasyControls> = easyControls.asStateFlow()

    /** The floating keys as they are now. */
    val pad: StateFlow<FloatingKeys> = floatingKeys.asStateFlow()

    /** The screen sizes and what each shows. */
    val sizes: StateFlow<ScreenSizes> = screenSizes.asStateFlow()

    /**
     * The active and the spare layouts, and the one each screen size shows. No screen reads them
     * yet: they show [sizes].
     */
    val layouts: StateFlow<Layouts> = allLayouts.asStateFlow()

    /** Makes [keys] the keys in effect and keeps them. */
    fun saveKeys(keys: Keybindings) = savedKeys.change(SettingsKey.Keybindings, SettingsJson::keys) { keys }

    /** Changes Easy controls by [change] and keeps the result. Icons are not swept here: see [sweepIcons]. */
    fun updateEasy(change: (EasyControls) -> EasyControls) =
        easyControls.change(SettingsKey.EasyControls, SettingsJson::easy, change)

    /** Changes the floating keys by [change] and keeps the result. */
    fun updatePad(change: (FloatingKeys) -> FloatingKeys) =
        floatingKeys.change(SettingsKey.KeyRemote, SettingsJson::pad, change)

    /** Changes the screen sizes by [change] and keeps the result. */
    fun updateSizes(change: (ScreenSizes) -> ScreenSizes) =
        screenSizes.change(SettingsKey.ScreenSizes, SettingsJson::sizes, change)

    /** Changes the layouts by [change] and keeps the result. */
    fun updateLayouts(change: (Layouts) -> Layouts) =
        allLayouts.change(SettingsKey.Layouts, SettingsJson::layouts, change)

    /** Changes this value by [change] and keeps it under [key] as [json] writes it. */
    private fun <T> MutableStateFlow<T>.change(
        key: SettingsKey,
        json: (T) -> JSONObject,
        change: (T) -> T,
    ) = synchronized(lock) {
        val next = change(value)
        prefs.edit { putString(key.id, json(next).toString()) }
        value = next
    }

    /**
     * What the first screen size starts with: the switches and the pad's place kept by an app from
     * before there were sizes, or null when it kept none: then it is the default layout.
     */
    private fun setupBefore(): SizeSetup? {
        val before = listOf(SettingsKey.EasyControls, SettingsKey.KeyRemote, SettingsKey.OldPadPlace)
        if (before.none(::has)) return null
        return SizeSetup(
            easy = read(SettingsKey.EasyControls, SettingsJson::wasOn) ?: true,
            pad = read(SettingsKey.KeyRemote, SettingsJson::wasOn) ?: true,
            place = read(SettingsKey.OldPadPlace) { SettingsJson.place(it) } ?: PadPlace.FIRST,
        )
    }

    /**
     * Forgets the SVGs no button and no floating key uses and deletes their files, with any other file in the
     * folder. While an import is pending it does nothing: undoing the import needs the SVGs from before.
     */
    fun sweepIcons() {
        synchronized(lock) {
            if (has(SettingsKey.ImportPending)) return
            updateEasy { it.swept(floatingKeys.value.usedIcons()) }
            val kept = easyControls.value.icons.keys
            iconFolder.listFiles()?.filter { it.name !in kept }?.forEach { it.delete() }
        }
    }

    /** Keeps [svg] as a new icon file drawn the way [colored] says; gives back its entry. */
    fun addIcon(
        svg: ByteArray,
        colored: Boolean,
    ): UserIcon =
        synchronized(lock) {
            iconFolder.mkdirs()
            val file = "${UUID.randomUUID()}.svg"
            File(iconFolder, file).writeBytes(svg)
            val icon = UserIcon(file, colored)
            updateEasy { it.copy(icons = it.icons + (file to icon)) }
            icon
        }

    /** The bytes of the icon [file], or null when it cannot be read. */
    fun iconBytes(file: String): ByteArray? = runCatching { File(iconFolder, file).readBytes() }.getOrNull()

    /**
     * Puts [easy] and [pad] in place of Easy controls and the floating keys, with the SVGs of
     * [svgs] by file as their icons: both are replaced as a whole. Files of the SVGs are written
     * new, and the ones nothing uses any more are deleted. What each screen size shows stays.
     */
    fun replaceControls(
        easy: EasyControls,
        pad: FloatingKeys,
        svgs: Map<String, ByteArray>,
    ) = synchronized(lock) {
        iconFolder.mkdirs()
        // New names, so a file of the old buttons and keys is never written over while they are in place.
        val names = svgs.keys.associateWith { "${UUID.randomUUID()}.svg" }
        for ((old, bytes) in svgs) File(iconFolder, names.getValue(old)).writeBytes(bytes)
        val renamed = renameIcons(easy, names)
        val renamedPad = renameIcons(pad, names)
        updateEasy { renamed }
        updatePad { renamedPad }
        sweepIcons()
    }

    /** Runs [block] while no other thread changes a value or an icon file. */
    internal fun <T> locked(block: () -> T): T = synchronized(lock) { block() }

    /** The stored text of [key], or null when it has none. */
    internal fun text(key: SettingsKey): String? = prefs.getString(key.id, null)

    /**
     * Writes [texts] to the disk in one step, a null taking its value away. False when the disk did
     * not take them: [text] gives them all the same. They are in effect after a [reload].
     */
    internal fun commit(texts: Map<SettingsKey, String?>): Boolean =
        synchronized(lock) {
            prefs.commit { for ((key, text) in texts) putString(key.id, text) }
        }

    /** Puts the values an import can change in effect as they are stored. */
    internal fun reload() =
        synchronized(lock) {
            savedKeys.value = readKeys()
            easyControls.value = readEasy()
            floatingKeys.value = readPad()
            allLayouts.value = readLayouts()
        }

    private fun readKeys() = read(SettingsKey.Keybindings) { SettingsJson.keys(it) } ?: Keybindings.DEFAULT

    private fun readEasy() = read(SettingsKey.EasyControls) { SettingsJson.easy(it) } ?: EasyControls.FIRST

    private fun readPad() = read(SettingsKey.KeyRemote) { SettingsJson.pad(it) } ?: FloatingKeys.FIRST

    private fun readLayouts() = read(SettingsKey.Layouts) { SettingsJson.layouts(it) } ?: Layouts()

    private fun has(key: SettingsKey): Boolean = prefs.contains(key.id)

    private fun <T> read(
        key: SettingsKey,
        parse: (JSONObject) -> T,
    ): T? {
        val text = prefs.getString(key.id, null) ?: return null
        return try {
            parse(JSONObject(text))
        } catch (_: JSONException) {
            null
        }
    }

    companion object {
        private const val PREFERENCES = "app_settings"
        private const val ICONS = "quick-icons"

        @Volatile private var app: AppSettings? = null

        /** The settings of this process; the first call reads them. */
        fun of(context: Context): AppSettings =
            app ?: synchronized(this) {
                app ?: context.applicationContext
                    .let { ctx ->
                        AppSettings(
                            ctx.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE),
                            File(ctx.filesDir, ICONS),
                        )
                    }.also { app = it }
            }

        /** Whether an import began and has not ended. */
        internal fun importPending(context: Context): Boolean =
            context
                .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .contains(SettingsKey.ImportPending.id)

        private fun renamed(
            icon: IconRef?,
            names: Map<String, String>,
        ): IconRef? = (icon as? IconRef.User)?.let { names[it.file]?.let(IconRef::User) } ?: icon

        /** [pad] with each user icon file renamed by [names]. */
        internal fun renameIcons(
            pad: FloatingKeys,
            names: Map<String, String>,
        ): FloatingKeys = pad.copy(keys = pad.keys.map { it?.copy(icon = renamed(it.icon, names)) })

        /** [easy] with each user icon file renamed by [names], in menus too; an icon not in [names] is dropped. */
        internal fun renameIcons(
            easy: EasyControls,
            names: Map<String, String>,
        ): EasyControls {
            fun rename(entry: QuickEntry): QuickEntry {
                val icon = renamed(entry.icon, names)
                return when (entry) {
                    is QuickEntry.Run -> entry.copy(icon = icon)
                    is QuickEntry.Menu -> entry.copy(icon = icon, items = entry.items.map(::rename))
                }
            }
            return easy.copy(
                buttons = easy.buttons.map(::rename),
                icons =
                    easy.icons.values
                        .mapNotNull { icon -> names[icon.file]?.let { icon.copy(file = it) } }
                        .associateBy { it.file },
            )
        }
    }
}
