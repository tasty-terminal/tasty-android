package dev.tasty.android.settings.transfer

import android.content.SharedPreferences
import dev.tasty.android.settings.LanguageStore
import dev.tasty.android.settings.SystemLanguage

/** The preferences, whose disk refuses each commit [fails] names by its number, from 1. */
internal class Disk(
    private val prefs: SharedPreferences,
) : SharedPreferences by prefs {
    var commits = 0
    var fails: (Int) -> Boolean = { false }

    override fun edit(): SharedPreferences.Editor = Edit(prefs.edit())

    private inner class Edit(
        private val editor: SharedPreferences.Editor,
    ) : SharedPreferences.Editor by editor {
        override fun putString(
            key: String,
            value: String?,
        ): SharedPreferences.Editor = apply { editor.putString(key, value) }

        // As the platform does it: what the disk refuses is in memory all the same.
        override fun commit(): Boolean = editor.commit() && !fails(++commits)
    }
}

/** The language the app keeps itself, whose disk refuses each value [refuses] says. */
internal class Store(
    var value: String?,
) : LanguageStore {
    var refuses: (String?) -> Boolean = { false }

    /** Runs when the language is read. */
    var reading: () -> Unit = {}

    override fun read(): String? {
        reading()
        return value
    }

    override fun write(value: String?) {
        this.value = value
    }

    override fun writeNow(value: String?): Boolean {
        this.value = value
        return !refuses(value)
    }

    override fun setAside(value: String) = write(null)
}

/** The language setting of the system, which refuses each value [refuses] says. */
internal class System(
    var tags: String,
) : SystemLanguage {
    var refuses: (String) -> Boolean = { false }

    override fun read(): String = tags

    override fun write(tags: String) {
        check(!refuses(tags)) { "the system refused $tags" }
        this.tags = tags
    }
}
