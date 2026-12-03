package dev.tasty.android.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Stored values and the choices they stand for. */
class AppLanguageTest {
    @Test
    fun noValueFollowsTheDevice() {
        assertEquals(AppLanguage.Device, AppLanguage.fromStored(null))
        assertEquals(AppLanguage.Device, AppLanguage.fromSystem(""))
        assertNull(AppLanguage.Device.stored)
    }

    @Test
    fun theDesktopNamesAreTheListedLanguages() {
        assertEquals(listOf("en", "ja", "ko", "zh-Hans"), AppLanguage.Listed.entries.map { it.tag })
        for (language in AppLanguage.Listed.entries) {
            assertEquals(language, AppLanguage.fromStored(language.tag))
            assertEquals(language, AppLanguage.fromSystem(language.tag))
            assertEquals(language.tag, language.stored)
        }
    }

    @Test
    fun anyOtherValueIsKeptAsItIs() {
        val others = listOf("zh-CN", "zh_CN", "zh-hans", "zh", "en-US", "EN", " en", "en ", "fr-FR", "")
        for (value in others) {
            assertEquals(AppLanguage.NotFound(value), AppLanguage.fromStored(value))
            assertEquals(value, AppLanguage.fromStored(value).stored)
        }
    }

    @Test
    fun aListOfSeveralLanguagesIsOneValue() {
        assertEquals(AppLanguage.NotFound("fr-FR,ja-JP"), AppLanguage.fromSystem("fr-FR,ja-JP"))
        assertEquals(AppLanguage.NotFound("ja,en"), AppLanguage.fromSystem("ja,en"))
    }

    @Test
    fun theScreenLanguageIsOneOfTheListed() {
        for (language in AppLanguage.Listed.entries) assertEquals(language, AppLanguage.fromTag(language.tag))
        assertEquals(AppLanguage.Listed.English, AppLanguage.fromTag("fr"))
        assertEquals(AppLanguage.Listed.English, AppLanguage.fromTag(""))
    }

    @Test
    fun eachLanguageHasItsOwnName() {
        assertEquals(
            4,
            AppLanguage.Listed.entries
                .map { it.label }
                .toSet()
                .size,
        )
    }

    @Test
    fun aLanguagePickedOnTheSystemScreenIsTheListedOne() {
        val picked =
            mapOf(
                "en-GB" to AppLanguage.Listed.English,
                "en-CA" to AppLanguage.Listed.English,
                "ja-JP" to AppLanguage.Listed.Japanese,
                "ko-KR" to AppLanguage.Listed.Korean,
                "ko-KP" to AppLanguage.Listed.Korean,
                "zh-Hans-CN" to AppLanguage.Listed.SimplifiedChinese,
                "zh-Hans-SG" to AppLanguage.Listed.SimplifiedChinese,
                "zh-Hans-HK" to AppLanguage.Listed.SimplifiedChinese,
            )
        for ((tag, language) in picked) assertEquals(tag, language, AppLanguage.fromSystem(tag))
    }

    @Test
    fun otherSystemValuesStayOutsideTheChoices() {
        val others =
            listOf(
                "zh-CN",
                "zh-TW",
                "zh-Hant-TW",
                "zh-Hant-HK",
                "fr-FR",
                "ja-JP,en",
                "ja-Jpan-JP",
                "ja-JP-u-ca-japanese",
            )
        for (tag in others) assertEquals(tag, AppLanguage.NotFound(tag), AppLanguage.fromSystem(tag))
    }

    @Test
    fun aStoredValueWithARegionStaysOutsideTheChoices() {
        assertEquals(AppLanguage.NotFound("ja-JP"), AppLanguage.fromStored("ja-JP"))
    }
}
