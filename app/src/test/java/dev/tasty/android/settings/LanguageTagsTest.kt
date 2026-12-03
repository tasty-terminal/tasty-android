package dev.tasty.android.settings

import org.junit.Assert.assertEquals
import org.junit.Test

/** Stored values read as language tags. */
class LanguageTagsTest {
    @Test
    fun aLanguageNamedTwiceIsReadOnce() {
        assertEquals("ja", LanguageSetting.parseTags("ja,ja"))
        assertEquals("ja,en", LanguageSetting.parseTags("ja,en,ja"))
    }

    @Test
    fun textThatNamesNoLanguageIsLeftOut() {
        assertEquals("", LanguageSetting.parseTags(""))
        assertEquals("", LanguageSetting.parseTags("zh_CN"))
        assertEquals("ja", LanguageSetting.parseTags(",ja"))
        assertEquals("en", LanguageSetting.parseTags("en,und"))
    }
}
