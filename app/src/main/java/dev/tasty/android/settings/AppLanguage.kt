package dev.tasty.android.settings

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

    /** One of the languages the app is translated to. [tag] is both the stored value and the language tag. */
    enum class Listed(
        val tag: String,
    ) : AppLanguage {
        English("en"),
        Japanese("ja"),
        Korean("ko"),
        SimplifiedChinese("zh-Hans"),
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
         */
        fun fromSystem(tags: String): AppLanguage = if (tags.isEmpty()) Device else fromStored(tags)
    }
}
