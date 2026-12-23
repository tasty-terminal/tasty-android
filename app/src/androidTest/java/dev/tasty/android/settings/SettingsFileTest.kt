package dev.tasty.android.settings

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The settings as JSON: what is kept between starts, and the file of Import and export. */
@RunWith(AndroidJUnit4::class)
class SettingsFileTest {
    private val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"><path d=\"M0 0h1v1z\"/></svg>".toByteArray()

    private fun settings(
        language: String? = "ko",
        keys: Keybindings = Keybindings.DEFAULT,
        easy: EasyControls = EasyControls.FIRST,
        svgs: Map<String, ByteArray> = emptyMap(),
        pad: FloatingKeys? = FloatingKeys.FIRST,
    ) = SettingsFile(language, keys, easy, svgs, pad)

    private fun roundTrip(file: SettingsFile): SettingsFile {
        val parsed = SettingsFile.parse(file.toJson().toString())
        return (parsed as SettingsFile.Parsed.Read).file
    }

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
    fun aFileCarriesItsSettingsAndSvgs() {
        val easy =
            EasyControls.FIRST
                .added(emptyList(), QuickEntry.Run(AppAction.NewTab, icon = IconRef.User("a.svg")))
                .copy(icons = mapOf("a.svg" to UserIcon("a.svg", colored = false)))
        val file = settings(keys = Preset.Mac.keys, easy = easy, svgs = mapOf("a.svg" to svg))
        val read = roundTrip(file)
        assertEquals("ko", read.language)
        assertEquals(Preset.Mac.keys, read.keys)
        assertEquals(easy, read.easy)
        assertArrayEquals(svg, read.svgs.getValue("a.svg"))
        assertEquals(0, read.changesFrom(file).count)
    }

    @Test
    fun anIconWhoseSvgIsNotCarriedIsDropped() {
        val easy =
            EasyControls.FIRST
                .added(emptyList(), QuickEntry.Run(AppAction.NewTab, icon = IconRef.User("a.svg")))
                .copy(icons = mapOf("a.svg" to UserIcon("a.svg", colored = false)))
        val read = roundTrip(settings(easy = easy))
        assertTrue(read.easy.icons.isEmpty())
    }

    /** Easy controls that hold the icon a floating key uses, and that pad. */
    private val iconEasy = EasyControls.FIRST.copy(icons = mapOf("a.svg" to UserIcon("a.svg", colored = true)))
    private val iconPad =
        FloatingKeys.FIRST
            .resized(3, 3)
            .with(2, 1, PadKey(KeyChord(ctrl = true, key = "c"), IconRef.User("a.svg")))

    @Test
    fun theFloatingKeysReadBackWithTheirIcons() {
        assertEquals(iconPad, SettingsJson.pad(SettingsJson.pad(iconPad)))
        val file = settings(easy = iconEasy, svgs = mapOf("a.svg" to svg), pad = iconPad)
        val read = roundTrip(file)
        assertEquals(iconPad, read.pad)
        assertArrayEquals(svg, read.svgs.getValue("a.svg"))
        assertEquals(0, read.changesFrom(file).count)
        assertEquals(1, read.changesFrom(settings()).count)
    }

    @Test
    fun aFileWithoutFloatingKeysLeavesThemAndTheirIcons() {
        val now = settings(easy = iconEasy, svgs = mapOf("a.svg" to svg), pad = iconPad)
        val old = roundTrip(settings(pad = null)).over(now, "ko")
        assertEquals(iconPad, old.pad)
        assertEquals(setOf("a.svg"), old.svgs.keys)
        assertEquals(0, old.changesFrom(now).count)
    }

    @Test
    fun aPlaceReadsBack() {
        val place = PadPlace(PadAxis.Start, PadAxis.Free(0.25f))
        assertEquals(place, SettingsJson.place(SettingsJson.place(place)))
    }

    @Test
    fun screenSizesReadBack() {
        val split = ScreenSize(360, 420, split = true)
        val setup =
            SizeSetup(easy = false, list = true, place = PadPlace(PadAxis.Start, PadAxis.Free(0.25f)))
                .turned(Edge.Left, on = true, screen = 360)
                .added(Edge.Left, BayWidget.Workspaces)
                .added(Edge.Left, BayWidget.Logo)
                .toggled(Edge.Left)
        val sizes =
            ScreenSizes()
                .rested(ScreenSize(360, 800))
                .setUp(ScreenSize(800, 360))
                .shared(split, ScreenSize(800, 360))
                .changed(split) { setup }
                .rested(split)
        assertEquals(setup, sizes.setup(ScreenSize(800, 360)))
        assertEquals(sizes, SettingsJson.sizes(SettingsJson.sizes(sizes)))
        assertEquals(ScreenSizes(), SettingsJson.sizes(JSONObject()))
    }

    @Test
    fun aWidgetStandsInOnePlaceAndWhereItFits() {
        val bars =
            JSONObject()
                .put("left", JSONObject().put("widgets", JSONArray().put("logo").put("workspaces")))
                .put("top", JSONObject().put("widgets", JSONArray().put("logo").put("workspaces").put("buttons")))
        val sizes = SettingsJson.sizes(JSONObject().put("first", JSONObject().put("bars", bars)))
        val read = checkNotNull(sizes.first)
        assertEquals(listOf(BayWidget.Logo, BayWidget.Workspaces), read.bay(Edge.Left).widgets)
        assertEquals(listOf(BayWidget.Buttons), read.bay(Edge.Top).widgets)
    }

    @Test
    fun theSwitchesOfAnOlderFileAreNoChange() {
        val now = settings()
        val json = now.toJson()
        json.getJSONObject("easyControls").put("on", false)
        json.getJSONObject("floatingKeys").put("on", false)
        val read = (SettingsFile.parse(json.toString()) as SettingsFile.Parsed.Read).file
        assertEquals(0, read.changesFrom(now).count)
        assertEquals(false, SettingsJson.wasOn(json.getJSONObject("easyControls")))
        assertEquals(true, SettingsJson.wasOn(JSONObject()))
    }

    @Test
    fun aFileThatTastyDidNotWriteIsRefused() {
        assertEquals(SettingsFile.Parsed.NotSettings, SettingsFile.parse("not json"))
        assertEquals(SettingsFile.Parsed.NotSettings, SettingsFile.parse("{\"format\":\"other\"}"))
    }

    @Test
    fun changesAreCountedOnePerSettingAndOnePerAction() {
        val now = settings()
        val next =
            settings(
                language = null,
                keys = Keybindings.DEFAULT.with(AppAction.NewTab, emptyList()).with(AppAction.RenameTab, emptyList()),
                easy = EasyControls.FIRST.copy(buttons = emptyList()),
            )
        val changes = next.changesFrom(now)
        assertTrue(changes.language && changes.buttons)
        assertEquals(listOf(AppAction.NewTab, AppAction.RenameTab), changes.keys)
        assertEquals(4, changes.count)
    }
}
