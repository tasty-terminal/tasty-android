package dev.tasty.android.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The keys of the actions, their presets and the edits the Keybindings pages make. */
class KeybindingsTest {
    private val ctrlW = KeyChord(ctrl = true, key = "w")

    @Test
    fun theDefaultIsTheDesktopsTastyPreset() {
        assertEquals(Preset.Tasty, Keybindings.DEFAULT.preset())
        assertEquals(listOf(KeyChord(alt = true, key = "t")), Keybindings.DEFAULT[AppAction.NewTab])
        assertEquals(ctrlW, Keybindings.DEFAULT[AppAction.CloseTab].single())
    }

    @Test
    fun everyPresetIsReadBackAsAPresetWithItsKeys() {
        for (preset in Preset.entries) assertEquals(preset, preset.keys.preset())
    }

    @Test
    fun anEditedSetIsNoPreset() {
        val edited = Keybindings.DEFAULT.with(AppAction.RenameTab, emptyList())
        assertNull(edited.preset())
        assertEquals(listOf(AppAction.RenameTab), edited.changedFrom(Keybindings.DEFAULT))
    }

    @Test
    fun aKeyMovedToAnotherActionLeavesTheOneThatHadIt() {
        val moved = Keybindings.DEFAULT.reassigned(ctrlW, AppAction.CloseSurface)
        assertEquals(AppAction.CloseSurface, moved.actionOf(ctrlW))
        assertEquals(emptyList<KeyChord>(), moved[AppAction.CloseTab])
        assertEquals(KeyChord(alt = true, key = "w"), moved[AppAction.CloseSurface].first())
    }

    @Test
    fun tokensThatNameNoKeyAreLeftOut() {
        val keys = Keybindings.of(mapOf(AppAction.NewTab to listOf("ctrl+t", "hyper+t", "Ctrl+T")))
        assertEquals(listOf(KeyChord(ctrl = true, key = "t")), keys[AppAction.NewTab])
        assertEquals(emptyList<KeyChord>(), keys[AppAction.CloseTab])
    }

    @Test
    fun theBaysTakeKeysAndHaveNoneInAnyPreset() {
        for (preset in Preset.entries) assertEquals(emptyList<KeyChord>(), preset.keys[AppAction.ToggleLeftBay])
        assertEquals(Edge.entries, AppAction.BINDABLE.mapNotNull { it.edge })
    }

    @Test
    fun closeMenuTakesNoKeys() {
        assertEquals(false, AppAction.CloseMenu in AppAction.BINDABLE)
        assertEquals(false, AppAction.ToggleFloatingKeys in AppAction.BINDABLE)
        assertEquals(AppAction.CloseMenu, AppAction.of("close_menu"))
    }
}
