package dev.tasty.android.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
 */
class AppSettings internal constructor(
    private val prefs: SharedPreferences,
    /** The folder of the user's SVGs. */
    val iconFolder: File,
) {
    private val savedKeys = MutableStateFlow(read(KEYS) { SettingsJson.keys(it) } ?: Keybindings.DEFAULT)
    private val easyControls = MutableStateFlow(read(EASY) { SettingsJson.easy(it) } ?: EasyControls.FIRST)

    private val floatingKeys = MutableStateFlow(read(PAD) { SettingsJson.pad(it) } ?: FloatingKeys.FIRST)
    private val screenSizes =
        MutableStateFlow(read(SIZES) { SettingsJson.sizes(it) } ?: ScreenSizes(first = setupBefore()))

    private val allLayouts = MutableStateFlow(read(LAYOUTS) { SettingsJson.layouts(it) } ?: Layouts())

    init {
        // Kept at once: the next change of the buttons or the keys writes them without the switch it is read from.
        if (!prefs.contains(SIZES)) updateSizes { it }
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
    fun saveKeys(keys: Keybindings) {
        prefs.edit { putString(KEYS, SettingsJson.keys(keys).toString()) }
        savedKeys.value = keys
    }

    /** Changes Easy controls by [change] and keeps the result. Icons are not swept here: see [sweepIcons]. */
    fun updateEasy(change: (EasyControls) -> EasyControls) {
        easyControls.update(change)
        prefs.edit { putString(EASY, SettingsJson.easy(easyControls.value).toString()) }
    }

    /** Changes the floating keys by [change] and keeps the result. */
    fun updatePad(change: (FloatingKeys) -> FloatingKeys) {
        floatingKeys.update(change)
        prefs.edit { putString(PAD, SettingsJson.pad(floatingKeys.value).toString()) }
    }

    /** Changes the screen sizes by [change] and keeps the result. */
    fun updateSizes(change: (ScreenSizes) -> ScreenSizes) {
        screenSizes.update(change)
        prefs.edit { putString(SIZES, SettingsJson.sizes(screenSizes.value).toString()) }
    }

    /** Changes the layouts by [change] and keeps the result. */
    fun updateLayouts(change: (Layouts) -> Layouts) {
        allLayouts.update(change)
        prefs.edit { putString(LAYOUTS, SettingsJson.layouts(allLayouts.value).toString()) }
    }

    /**
     * What the first screen size starts with: the switches and the pad's place kept by an app from
     * before there were sizes, or null when it kept none: then it is the default layout.
     */
    private fun setupBefore(): SizeSetup? {
        if (listOf(EASY, PAD, PLACE).none(prefs::contains)) return null
        return SizeSetup(
            easy = read(EASY, SettingsJson::wasOn) ?: true,
            pad = read(PAD, SettingsJson::wasOn) ?: true,
            place = read(PLACE) { SettingsJson.place(it) } ?: PadPlace.FIRST,
        )
    }

    /**
     * Forgets the SVGs no button and no floating key uses and deletes their files, with any other file in the
     * folder.
     */
    fun sweepIcons() {
        updateEasy { it.swept(floatingKeys.value.usedIcons()) }
        val kept = easyControls.value.icons.keys
        iconFolder.listFiles()?.filter { it.name !in kept }?.forEach { it.delete() }
    }

    /** Keeps [svg] as a new icon file drawn the way [colored] says; gives back its entry. */
    fun addIcon(
        svg: ByteArray,
        colored: Boolean,
    ): UserIcon {
        iconFolder.mkdirs()
        val file = "${UUID.randomUUID()}.svg"
        File(iconFolder, file).writeBytes(svg)
        val icon = UserIcon(file, colored)
        updateEasy { it.copy(icons = it.icons + (file to icon)) }
        return icon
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
    ) {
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

    private fun <T> read(
        key: String,
        parse: (JSONObject) -> T,
    ): T? {
        val text = prefs.getString(key, null) ?: return null
        return try {
            parse(JSONObject(text))
        } catch (_: JSONException) {
            null
        }
    }

    companion object {
        private const val PREFERENCES = "app_settings"
        private const val KEYS = "keybindings"
        private const val EASY = "easy_controls"
        private const val PAD = "floating_keys"

        /** Read only: where an app from before screen sizes kept the pad's place. */
        private const val PLACE = "floating_keys_place"

        private const val SIZES = "screen_sizes"
        private const val LAYOUTS = "layouts"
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

        private fun renamed(
            icon: IconRef?,
            names: Map<String, String>,
        ): IconRef? = (icon as? IconRef.User)?.let { names[it.file]?.let(IconRef::User) } ?: icon

        /** [pad] with each user icon file renamed by [names]. */
        internal fun renameIcons(
            pad: FloatingKeys,
            names: Map<String, String>,
        ): FloatingKeys = pad.copy(keys = pad.keys.map { it?.copy(icon = renamed(it.icon, names)) })

        /** [easy] with each user icon file renamed by [names]; an icon not in [names] is dropped. */
        internal fun renameIcons(
            easy: EasyControls,
            names: Map<String, String>,
        ): EasyControls {
            fun rename(entry: QuickEntry): QuickEntry {
                val icon = renamed(entry.icon, names)
                return when (entry) {
                    is QuickEntry.Run -> entry.copy(icon = icon)
                    is QuickEntry.Menu -> entry.copy(icon = icon)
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
