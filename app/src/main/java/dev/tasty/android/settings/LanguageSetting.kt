package dev.tasty.android.settings

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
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
) {
    /** The setting as it is stored now. */
    fun current(): AppLanguage =
        system?.let { AppLanguage.fromSystem(it.read()) } ?: AppLanguage.fromStored(store.read())

    /**
     * Makes [choice] the setting. True when the caller has to make its activity again to show it;
     * from Android 13 on the system does that itself.
     *
     * Choosing what is already set writes nothing and makes nothing again. From Android 13 on a
     * choice in the app also ends the wait of a value that has not moved to the system yet.
     */
    fun choose(choice: AppLanguage): Boolean {
        val system = system
        if (system == null) {
            if (choice is AppLanguage.NotFound || choice.stored == store.read()) return false
            store.write(choice.stored)
            return true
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
        return false
    }

    companion object {
        private val moved = AtomicBoolean(false)

        fun of(context: Context): LanguageSetting =
            LanguageSetting(PreferencesLanguageStore(context), systemLanguage(context))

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
