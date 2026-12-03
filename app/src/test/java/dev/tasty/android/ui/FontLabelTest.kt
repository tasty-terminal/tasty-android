package dev.tasty.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class FontLabelTest {
    @Test
    fun englishAndKoreanLabelsAreMono() {
        assertEquals(TastyTokens.fontMono, TastyTokens.fontLabel("en"))
        assertEquals(TastyTokens.fontMono, TastyTokens.fontLabel("ko"))
    }

    @Test
    fun japaneseAndChineseLabelsTakeTheUiFace() {
        assertEquals(TastyTokens.fontUi, TastyTokens.fontLabel("ja"))
        assertEquals(TastyTokens.fontUi, TastyTokens.fontLabel("zh"))
    }
}
