package dev.tasty.android.settings

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import dev.tasty.android.settings.transfer.SettingsImport
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The app language setting: what is chosen now, and choosing. From Android 13 on the system's
 * per-app language is the setting ([system]), so the system's own app language screen and the app
 * show the same value. Before that there is no such system setting ([system] is null) and the app
 * keeps the value in [store] and applies it to each activity as it is made.
 */
class LanguageSetting internal constructor(
    private val store: LanguageStore,
    private val system: SystemLanguage?,
    /** Runs once the user has chosen a language, also the one that is set. */
    private val chosen: () -> Unit = {},
) {
    /** The setting as it is stored now. */
    fun current(): AppLanguage =
        system?.let { AppLanguage.fromSystem(it.read()) } ?: AppLanguage.fromStored(store.read())

    /**
     * Makes [choice] the setting. True when the caller has to make its activity again to show it;
     * from Android 13 on the system does that itself.
     *
     * Choosing what is already set writes nothing and makes nothing again. From Android 13 on a
     * choice in the app also ends the wait of a value that has not moved to the system yet. An import
     * that is pending leaves the language alone from then on.
     */
    fun choose(choice: AppLanguage): Boolean {
        val system = system
        if (system == null) {
            if (choice is AppLanguage.NotFound) return false
            val changes = choice.stored != store.read()
            if (changes) store.write(choice.stored)
            chosen()
            return changes
        }
        val wanted = choice.stored.orEmpty()
        val same = choice is AppLanguage.NotFound || AppLanguage.fromSystem(system.read()) == choice
        val set =
            same ||
                runCatching {
                    system.write(wanted)
                    system.read() == wanted
                }.getOrDefault(false)
        if (set && store.read() != null) store.write(null)
        if (set && choice !is AppLanguage.NotFound) chosen()
        return false
    }

    /** Where the setting is kept, as it is there now. */
    internal fun kept(): KeptLanguage = KeptLanguage(system?.read(), store.read())

    /** What is kept where once [choice] is the setting. No value waits for the system then. */
    internal fun kept(choice: AppLanguage): KeptLanguage =
        if (system == null) KeptLanguage(null, choice.stored) else KeptLanguage(choice.stored.orEmpty(), null)

    /**
     * Makes [language] what is kept and reads it back. False when it is not kept so, or the disk did
     * not take it. The screen is not made again here; before Android 13 that is the caller's part.
     */
    internal fun keep(language: KeptLanguage): Boolean {
        val system = system
        val tags = language.system
        if (system != null && tags != null && !keep(tags, system)) return false
        return store.read() == language.store || (store.writeNow(language.store) && store.read() == language.store)
    }

    /**
     * Whether the language is neither [before] nor [after], so that someone else has set it since: the
     * user, in the app or on the system's screen. False when the system does not say.
     */
    internal fun changedFrom(
        before: KeptLanguage,
        after: KeptLanguage,
    ): Boolean = runCatching { !isSet(before) && !isSet(after) }.getOrDefault(false)

    /** Whether [language] is the setting. One from before Android 13 is, as long as the system has none. */
    private fun isSet(language: KeptLanguage): Boolean {
        val tags = system?.read()
        if (tags != null && language.system != null) return tags == language.system
        return tags.isNullOrEmpty() && store.read() == language.store
    }

    private fun keep(
        tags: String,
        system: SystemLanguage,
    ): Boolean =
        runCatching {
            if (system.read() != tags) system.write(tags)
            system.read() == tags
        }.getOrDefault(false)

    companion object {
        private val moved = AtomicBoolean(false)

        fun of(context: Context): LanguageSetting =
            LanguageSetting(PreferencesLanguageStore(context), systemLanguage(context)) {
                SettingsImport.languageChosen(context)
            }

        /**
         * The context an activity made on [base] reads its resources from. Before Android 13 a
         * stored language is put over the device's; otherwise it is [base] itself.
         */
        fun localized(base: Context): Context {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return base
            val stored = PreferencesLanguageStore(base).read() ?: return base
            val locales = LocaleList.forLanguageTags(parseTags(stored))
            if (locales.isEmpty) return base
            return base.createConfigurationContext(Configuration().apply { setLocales(locales) })
        }

        /**
         * From Android 13 on, moves a language stored on an older Android to the system. Only the
         * first call of a process does anything, so an activity made again does not repeat it.
         */
        fun moveToSystemOnce(context: Context) {
            val system = systemLanguage(context) ?: return
            if (!moved.compareAndSet(false, true)) return
            moveToSystem(PreferencesLanguageStore(context), system, ::parseTags)
        }

        private fun systemLanguage(context: Context): SystemLanguage? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) LocaleManagerLanguage(context) else null

        /**
         * A stored value read as a list of language tags; empty when it holds no language. The
         * platform reads text that is no language tag as the tag `und`, which names no language,
         * so those are left out. A language named twice is kept once: before Android 13 a locale
         * list with a repeated language cannot be made.
         */
        internal fun parseTags(value: String): String =
            value
                .split(',')
                .map { Locale.forLanguageTag(it) }
                .filter { it.language.isNotEmpty() }
                .distinct()
                .joinToString(",") { it.toLanguageTag() }
    }
}

/**
 * The language setting as it is kept: the [system]'s list of tags, null before Android 13, and the
 * value in the app's own [store], null when there is none.
 */
internal data class KeptLanguage(
    val system: String?,
    val store: String?,
)
