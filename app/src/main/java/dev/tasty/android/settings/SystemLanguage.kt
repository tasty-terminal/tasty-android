package dev.tasty.android.settings

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import android.os.LocaleList
import androidx.annotation.RequiresApi

/**
 * The system's per-app language of Android 13 and later, as one comma separated list of language
 * tags. An empty list follows the device.
 */
internal interface SystemLanguage {
    fun read(): String

    /** Sets the list. The system applies it to the running app by making its activities again. */
    fun write(tags: String)
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class LocaleManagerLanguage(
    context: Context,
) : SystemLanguage {
    private val manager = context.getSystemService(LocaleManager::class.java)

    override fun read(): String = manager.applicationLocales.toLanguageTags()

    override fun write(tags: String) {
        manager.applicationLocales = LocaleList.forLanguageTags(tags)
    }
}
