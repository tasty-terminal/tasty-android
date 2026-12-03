package dev.tasty.android.settings

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** How a stored value is read as language tags on this Android. */
@RunWith(AndroidJUnit4::class)
class LanguageTagsTest {
    @Test
    fun aStoredValueIsReadAsTheTagsItHolds() {
        val cases =
            listOf(
                "en" to "en",
                "zh-Hans" to "zh-Hans",
                "zh-hans" to "zh-Hans",
                "EN" to "en",
                "zh-CN" to "zh-CN",
                "zh-Hant-TW" to "zh-Hant-TW",
                "fr-FR,ja-JP" to "fr-FR,ja-JP",
                "ja,ja" to "ja",
                "ja," to "ja",
                ",ja" to "ja",
                "en,und" to "en",
                "fr-FR, ja-JP" to "fr-FR",
                "" to "",
                " " to "",
                " en" to "",
                "zh_CN" to "",
                "und" to "",
                "???" to "",
            )
        val read = cases.map { (value, _) -> value to LanguageSetting.parseTags(value) }
        for ((value, tags) in read) Log.i("LanguageTags", "'$value' -> '$tags'")
        assertEquals(cases, read)
    }
}
