package dev.tasty.android.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/** Settings kept apart from the app's own, for one test: preferences and an icon folder under [name]. */
class StoredSettings(
    name: String,
) {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    val prefs: SharedPreferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    val icons = File(context.cacheDir, name)

    /** The settings as the next start of the app reads them. */
    fun read(): AppSettings = AppSettings(prefs, icons)

    fun clear() {
        prefs.edit(commit = true) { clear() }
        icons.deleteRecursively()
    }
}
