package dev.tasty.android.settings

import android.content.Context
import androidx.annotation.StringRes
import io.github.tasty_terminal.tasty.R
import java.util.Locale

/**
 * The app language setting. Its stored names are the desktop's `general.language` values, and a
 * value compares to them exactly: `zh-CN` or `en-US` is not one of them.
 */
sealed interface AppLanguage {
    /** The value as it is stored; null when nothing is stored. */
    val stored: String?

    /** Follow the device language. Nothing is stored for it. */
    data object Device : AppLanguage {
        override val stored: String? = null
    }

    /**
     * One of the languages the app is translated to. [tag] is both the stored value and the language
     * tag; [label] is the language under its own name, the same on every screen language.
     */
    enum class Listed(
        val tag: String,
        @param:StringRes val label: Int,
    ) : AppLanguage {
        English("en", R.string.language_name_en),
        Japanese("ja", R.string.language_name_ja),
        Korean("ko", R.string.language_name_ko),
        SimplifiedChinese("zh-Hans", R.string.language_name_zh_hans),
        ;

        override val stored: String get() = tag
    }

    /**
     * A stored value that is none of the listed ones, kept as it was read. The setting shows it as
     * it is and never writes over it; choosing it again changes nothing.
     */
    data class NotFound(
        val value: String,
    ) : AppLanguage {
        override val stored: String get() = value
    }

    companion object {
        /** The setting a stored value stands for; null is no value. */
        fun fromStored(value: String?): AppLanguage =
            when (value) {
                null -> Device
                else -> Listed.entries.firstOrNull { it.tag == value } ?: NotFound(value)
            }

        /**
         * The setting the system's app language list stands for. [tags] is the whole list as one
         * comma separated value; an empty list follows the device.
         *
         * The system's own app language screen does not write the listed tag: it adds the region
         * the user picks, and for Chinese the script too (`ja-JP`, `en-GB`, `ko-KP`,
         * `zh-Hans-SG`). Such a value stands for the listed language it was picked from, so both
         * screens show the same choice. Any other form, such as `zh-CN` or `zh-TW`, is outside
         * the choices.
         */
        fun fromSystem(tags: String): AppLanguage =
            when {
                tags.isEmpty() -> Device
                else -> pickedInSystem(tags) ?: fromStored(tags)
            }

        /**
         * The listed language a value in the form the system's app language screen writes stands
         * for: one tag of the language, the script for Chinese, and a region, nothing more.
         */
        internal fun pickedInSystem(tag: String): Listed? {
            if (tag.contains(',')) return null
            val locale = Locale.forLanguageTag(tag)
            if (locale.toLanguageTag() != tag || locale.country.isEmpty()) return null
            if (locale.variant.isNotEmpty() || locale.extensionKeys.isNotEmpty()) return null
            val listed = "${locale.language}-${locale.script}".removeSuffix("-")
            return Listed.entries.firstOrNull { it.tag == listed }
        }

        /**
         * The language the words of [context] are in. It is read from the resources in use, which
         * say what they are written in: the locale list does not tell it, since Android may fall
         * back to the default English resources for a list that names other languages.
         */
        fun onScreen(context: Context): Listed = fromTag(context.getString(R.string.settings_language_on_screen))

        /** The listed language with [tag]; English for a tag that is none of them. */
        internal fun fromTag(tag: String): Listed = Listed.entries.firstOrNull { it.tag == tag } ?: Listed.English
    }
}
