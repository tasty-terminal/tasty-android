package dev.tasty.android.settings

/**
 * The parts of the settings that leave the app and enter it, by the name a settings document has
 * for each. [Language] is kept apart from the others ([LanguageStore]).
 */
enum class ExportedSection(
    val id: String,
) {
    Language("language"),
    Layouts("layouts"),
    Keybindings("keybindings"),
    EasyControls("easy_controls"),
    KeyRemote("key_remote"),
}

/** Whether a stored value leaves the app with the settings. */
sealed interface KeyUse {
    /** It leaves as [section]. */
    data class Exported(
        val section: ExportedSection,
    ) : KeyUse

    /** It stays on this device; [why] says what for. */
    data class Kept(
        val why: String,
    ) : KeyUse
}

/**
 * Every value [AppSettings] keeps, by its [id] in the app's preferences. A new one does not compile
 * until [use] says whether it is exported, so none is forgotten there.
 */
enum class SettingsKey(
    val id: String,
) {
    Keybindings("keybindings"),

    /** The buttons and the list of the user's SVGs. The SVGs are files ([AppSettings.iconFolder]). */
    EasyControls("easy_controls"),
    KeyRemote("floating_keys"),
    Layouts("layouts"),
    ScreenSizes("screen_sizes"),
    OldPadPlace("floating_keys_place"),

    /** What an import that has not ended needs to end or to be undone. */
    ImportPending("import_pending"),
    ;

    val use: KeyUse
        get() =
            when (this) {
                Keybindings -> KeyUse.Exported(ExportedSection.Keybindings)
                EasyControls -> KeyUse.Exported(ExportedSection.EasyControls)
                KeyRemote -> KeyUse.Exported(ExportedSection.KeyRemote)
                Layouts -> KeyUse.Exported(ExportedSection.Layouts)
                ScreenSizes -> KeyUse.Kept("it is tied to the sizes of this screen, and the layouts take its place")
                OldPadPlace -> KeyUse.Kept("only an app from before screen sizes wrote it")
                ImportPending -> KeyUse.Kept("it is about an import on this device")
            }
}
