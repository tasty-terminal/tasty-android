package dev.tasty.android.settings

import android.content.Context
import androidx.core.content.edit

/**
 * Where the app keeps its language setting itself. Before Android 13 this is the setting; from
 * Android 13 on the system keeps it, and a value found here waits to be moved there.
 */
internal interface LanguageStore {
    /** The stored value as it was written; null when there is none. */
    fun read(): String?

    /** Stores [value]; null removes the value. */
    fun write(value: String?)

    /** Stores [value] on the disk before it returns, null removing it; false when the disk did not take it. */
    fun writeNow(value: String?): Boolean

    /**
     * Takes [value] out of the setting and keeps it as a record of a value that could not be moved
     * to the system. Both happen in one edit.
     */
    fun setAside(value: String)
}

/** The store in the app's `settings` preferences, under the desktop's setting name. */
internal class PreferencesLanguageStore(
    context: Context,
) : LanguageStore {
    private val preferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun read(): String? = preferences.getString(KEY, null)

    override fun write(value: String?) {
        preferences.edit { if (value == null) remove(KEY) else putString(KEY, value) }
    }

    // A null text takes the value away.
    override fun writeNow(value: String?): Boolean = preferences.commit { putString(KEY, value) }

    override fun setAside(value: String) {
        preferences.edit {
            putString(KEY_UNMIGRATED, value)
            remove(KEY)
        }
    }

    companion object {
        const val FILE = "settings"
        const val KEY = "general.language"
        const val KEY_UNMIGRATED = "general.language.unmigrated"
    }
}
