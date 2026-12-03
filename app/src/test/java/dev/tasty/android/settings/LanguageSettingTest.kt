package dev.tasty.android.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reading and choosing the app language, with and without the system's per-app language. */
class LanguageSettingTest {
    @Test
    fun withoutTheSystemSettingTheStoreIsTheSetting() {
        val store = FakeStore()
        val setting = LanguageSetting(store, null)
        assertEquals(AppLanguage.Device, setting.current())

        assertTrue(setting.choose(AppLanguage.Listed.Japanese))
        assertEquals("ja", store.value)
        assertEquals(AppLanguage.Listed.Japanese, setting.current())

        assertTrue(setting.choose(AppLanguage.Device))
        assertNull(store.value)
        assertEquals(AppLanguage.Device, setting.current())
    }

    @Test
    fun withoutTheSystemSettingTheSameChoiceWritesNothing() {
        val store = FakeStore("ko")
        val setting = LanguageSetting(store, null)
        assertFalse(setting.choose(AppLanguage.Listed.Korean))
        assertEquals(0, store.edits)

        val empty = FakeStore()
        assertFalse(LanguageSetting(empty, null).choose(AppLanguage.Device))
        assertEquals(0, empty.edits)
    }

    @Test
    fun withoutTheSystemSettingAValueOutsideTheListIsShownAndKept() {
        val store = FakeStore("zh-CN")
        val setting = LanguageSetting(store, null)
        assertEquals(AppLanguage.NotFound("zh-CN"), setting.current())
        assertFalse(setting.choose(AppLanguage.NotFound("zh-CN")))
        assertEquals("zh-CN", store.value)
        assertEquals(0, store.edits)
    }

    @Test
    fun theSystemSettingIsReadAndWritten() {
        val store = FakeStore()
        val system = FakeSystem("ko")
        val setting = LanguageSetting(store, system)
        assertEquals(AppLanguage.Listed.Korean, setting.current())

        assertFalse(setting.choose(AppLanguage.Listed.SimplifiedChinese))
        assertEquals(listOf("zh-Hans"), system.written)
        assertEquals(AppLanguage.Listed.SimplifiedChinese, setting.current())

        assertFalse(setting.choose(AppLanguage.Device))
        assertEquals(listOf("zh-Hans", ""), system.written)
        assertEquals(AppLanguage.Device, setting.current())
        assertEquals(0, store.edits)
    }

    @Test
    fun theSameChoiceDoesNotWriteToTheSystem() {
        val system = FakeSystem("ja")
        val setting = LanguageSetting(FakeStore(), system)
        setting.choose(AppLanguage.Listed.Japanese)
        assertEquals(emptyList<String>(), system.written)

        val following = FakeSystem()
        LanguageSetting(FakeStore(), following).choose(AppLanguage.Device)
        assertEquals(emptyList<String>(), following.written)
    }

    @Test
    fun aSystemListOutsideTheChoicesIsShownAndKept() {
        val system = FakeSystem("fr-FR,ja-JP")
        val setting = LanguageSetting(FakeStore(), system)
        assertEquals(AppLanguage.NotFound("fr-FR,ja-JP"), setting.current())
        setting.choose(AppLanguage.NotFound("fr-FR,ja-JP"))
        assertEquals(emptyList<String>(), system.written)
        assertEquals("fr-FR,ja-JP", system.tags)
    }

    @Test
    fun aNewChoiceEndsTheWaitOfAValueNotYetMoved() {
        val store = FakeStore("ja")
        val system = FakeSystem()
        LanguageSetting(store, system).choose(AppLanguage.Listed.Korean)
        assertEquals("ko", system.tags)
        assertNull(store.value)
        // The next start has nothing left to move, so the old value does not come back.
        assertEquals(LanguageMove.Nothing, moveToSystem(store, system) { it })
        assertEquals("ko", system.tags)
    }

    @Test
    fun theSameChoiceEndsTheWaitWithoutWritingToTheSystem() {
        val store = FakeStore("ja")
        val system = FakeSystem()
        LanguageSetting(store, system).choose(AppLanguage.Device)
        assertEquals(emptyList<String>(), system.written)
        assertNull(store.value)
        assertEquals(LanguageMove.Nothing, moveToSystem(store, system) { it })
        assertEquals("", system.tags)
    }

    @Test
    fun aChoiceTheSystemRefusedKeepsTheWaitingValue() {
        val store = FakeStore("ja")
        val system = FakeSystem(failing = true)
        assertFalse(LanguageSetting(store, system).choose(AppLanguage.Listed.Korean))
        assertEquals("ja", store.value)
        assertEquals("", system.tags)
    }

    @Test
    fun aLanguagePickedOnTheSystemScreenIsChosenAlready() {
        val system = FakeSystem("ja-JP")
        val setting = LanguageSetting(FakeStore(), system)
        assertEquals(AppLanguage.Listed.Japanese, setting.current())
        assertFalse(setting.choose(AppLanguage.Listed.Japanese))
        assertEquals(emptyList<String>(), system.written)
        assertEquals("ja-JP", system.tags)

        setting.choose(AppLanguage.Listed.Korean)
        assertEquals(listOf("ko"), system.written)
    }
}
