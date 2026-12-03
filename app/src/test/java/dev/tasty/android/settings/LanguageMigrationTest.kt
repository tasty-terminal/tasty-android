package dev.tasty.android.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Moving a language the app stored itself into the system's per-app language. */
class LanguageMigrationTest {
    private val asIs: (String) -> String = { it }

    @Test
    fun nothingStoredMovesNothing() {
        val store = FakeStore()
        val system = FakeSystem()
        assertEquals(LanguageMove.Nothing, moveToSystem(store, system, asIs))
        assertEquals(emptyList<String>(), system.written)
        assertEquals(0, store.edits)
    }

    @Test
    fun aLanguageTheSystemAlreadyHasWins() {
        val store = FakeStore("ja")
        val system = FakeSystem("ko")
        assertEquals(LanguageMove.SystemWins, moveToSystem(store, system, asIs))
        assertEquals("ko", system.tags)
        assertEquals(emptyList<String>(), system.written)
        assertNull(store.value)
    }

    @Test
    fun aStoredLanguageMovesAndIsDropped() {
        val store = FakeStore("zh-Hans")
        val system = FakeSystem()
        assertEquals(LanguageMove.Moved("zh-Hans", "zh-Hans"), moveToSystem(store, system, asIs))
        assertEquals("zh-Hans", system.tags)
        assertNull(store.value)
        assertNull(store.kept)
    }

    @Test
    fun aValueOutsideTheListMovesAsItWasRead() {
        val store = FakeStore("fr-FR")
        val system = FakeSystem()
        assertEquals(LanguageMove.Moved("fr-FR", "fr-FR"), moveToSystem(store, system, asIs))
        assertEquals("fr-FR", system.tags)
        assertNull(store.value)
    }

    @Test
    fun theSystemIsComparedWithWhatWasSentNotWithTheStoredText() {
        val store = FakeStore("zh_CN")
        val system = FakeSystem()
        val move = moveToSystem(store, system) { "zh-CN" }
        assertEquals(LanguageMove.Moved("zh_CN", "zh-CN"), move)
        assertEquals(listOf("zh-CN"), system.written)
        assertNull(store.value)
    }

    @Test
    fun aValueThatHoldsNoLanguageIsSetAsideInOneEdit() {
        val store = FakeStore("???")
        val system = FakeSystem()
        assertEquals(LanguageMove.SetAside("???"), moveToSystem(store, system) { "" })
        assertEquals(emptyList<String>(), system.written)
        assertNull(store.value)
        assertEquals("???", store.kept)
        assertEquals(1, store.edits)
        // The next start finds nothing to move.
        assertEquals(LanguageMove.Nothing, moveToSystem(store, system) { "" })
        assertEquals("???", store.kept)
    }

    @Test
    fun aRefusedWriteKeepsTheValueForTheNextStart() {
        val store = FakeStore("ja")
        val system = FakeSystem(failing = true)
        assertEquals(LanguageMove.Waiting("ja", "ja"), moveToSystem(store, system, asIs))
        assertEquals("ja", store.value)
        assertEquals(0, store.edits)
        // Next start, the system still empty: the move is tried again.
        system.failing = false
        assertEquals(LanguageMove.Moved("ja", "ja"), moveToSystem(store, system, asIs))
        assertEquals("ja", system.tags)
        assertNull(store.value)
    }

    @Test
    fun aListTheSystemDidNotKeepLeavesTheValueWaiting() {
        val store = FakeStore("ja")
        val dropped = FakeSystem(take = { "" })
        assertEquals(LanguageMove.Waiting("ja", "ja"), moveToSystem(store, dropped, asIs))
        assertEquals("ja", store.value)

        val changed = FakeSystem(take = { "ja-JP" })
        assertEquals(LanguageMove.Waiting("ja", "ja"), moveToSystem(store, changed, asIs))
        assertEquals("ja", store.value)
        // Next start the system gives a language back: it wins and the stored value goes.
        assertEquals(LanguageMove.SystemWins, moveToSystem(store, changed, asIs))
        assertEquals("ja-JP", changed.tags)
        assertNull(store.value)
    }

    @Test
    fun afterTheMoveAResetInTheSystemStaysReset() {
        val store = FakeStore("ko")
        val system = FakeSystem()
        moveToSystem(store, system, asIs)
        system.tags = ""
        assertEquals(LanguageMove.Nothing, moveToSystem(store, system, asIs))
        assertEquals("", system.tags)
    }
}
