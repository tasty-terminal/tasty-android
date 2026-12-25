package dev.tasty.android.settings

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** The settings as JSON, as they are kept between starts. */
@RunWith(AndroidJUnit4::class)
class SettingsJsonTest {
    @Test
    fun keysReadBackAsTheyWereWritten() {
        val keys = Preset.WindowsLinux.keys.with(AppAction.RenameTab, emptyList())
        assertEquals(keys, SettingsJson.keys(SettingsJson.keys(keys)))
    }

    @Test
    fun anActionTheJsonLeavesOutKeepsItsDefaultKeys() {
        val json = JSONObject().put("new_tab", JSONArray().put("ctrl+t"))
        val keys = SettingsJson.keys(json)
        assertEquals(listOf(KeyChord(ctrl = true, key = "t")), keys[AppAction.NewTab])
        assertEquals(Keybindings.DEFAULT[AppAction.CloseTab], keys[AppAction.CloseTab])
    }

    @Test
    fun theFirstSetupReadsBackAsItself() {
        assertEquals(EasyControls.FIRST, SettingsJson.easy(SettingsJson.easy(EasyControls.FIRST)))
    }

    @Test
    fun ownWordsAndUserIconsReadBack() {
        val easy =
            EasyControls(
                buttons =
                    listOf(
                        QuickEntry.Run(AppAction.RenameTab, Words.Own("Rename"), IconRef.User("a.svg")),
                        QuickEntry.Menu(3, emptyList(), note = Words.Own("Pick one"), icon = IconRef.Tasty("star")),
                    ),
                icons = mapOf("a.svg" to UserIcon("a.svg", colored = true)),
            )
        assertEquals(easy, SettingsJson.easy(SettingsJson.easy(easy)))
    }

    @Test
    fun menusDeeperThanFiveLevelsAreCut() {
        var entry: QuickEntry = QuickEntry.Run(AppAction.NewTab)
        repeat(7) { entry = QuickEntry.Menu(it + 1, listOf(entry)) }
        val read = SettingsJson.easy(SettingsJson.easy(EasyControls(listOf(entry))))
        var depth = 0
        var menu = read.buttons.single() as? QuickEntry.Menu
        while (menu != null) {
            depth++
            menu = menu.items.singleOrNull() as? QuickEntry.Menu
        }
        assertEquals(EasyControls.MAX_LEVEL, depth)
    }

    @Test
    fun theFloatingKeysReadBackWithTheirIcons() {
        val pad =
            FloatingKeys.FIRST
                .resized(3, 3)
                .with(2, 1, PadKey(KeyChord(ctrl = true, key = "c"), IconRef.User("a.svg")))
        assertEquals(pad, SettingsJson.pad(SettingsJson.pad(pad)))
    }

    @Test
    fun aPlaceReadsBack() {
        val place = PadPlace(PadAxis.Start, PadAxis.Free(0.25f))
        assertEquals(place, SettingsJson.place(SettingsJson.place(place)))
    }

    @Test
    fun theSwitchesOfAnOlderAppAreNotRead() {
        val easy = SettingsJson.easy(EasyControls.FIRST).put("on", false)
        val pad = SettingsJson.pad(FloatingKeys.FIRST).put("on", false)
        assertEquals(EasyControls.FIRST, SettingsJson.easy(easy))
        assertEquals(FloatingKeys.FIRST, SettingsJson.pad(pad))
    }
}
