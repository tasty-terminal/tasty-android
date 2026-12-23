package dev.tasty.android.settings.transfer

import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.BayWidth
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.GivenWords
import dev.tasty.android.settings.IconRef
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.Keybindings
import dev.tasty.android.settings.Layout
import dev.tasty.android.settings.LayoutBay
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.PadAxis
import dev.tasty.android.settings.PadKey
import dev.tasty.android.settings.PadPlace
import dev.tasty.android.settings.QuickEntry
import dev.tasty.android.settings.UserIcon
import dev.tasty.android.settings.Words
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_account.EasyControlEntry
import uniffi.tasty_account.EasyControlsSection
import uniffi.tasty_account.Icon
import uniffi.tasty_account.KeyRemoteSection
import uniffi.tasty_account.KeyToken
import uniffi.tasty_account.KeybindingsSection
import uniffi.tasty_account.LanguageSection
import uniffi.tasty_account.RemoteKey
import uniffi.tasty_account.UserSvg

/** The app's settings as sections of a document, and sections of a document as the app's settings. */
class SectionsTest {
    private val svgs =
        mapOf(
            "a.svg" to "<svg>가</svg>".toByteArray(),
            "b.svg" to "<svg/>".toByteArray(),
            // Latin-1 for é, which is not UTF-8.
            "latin.svg" to byteArrayOf('<'.code.toByte(), 0xE9.toByte(), '>'.code.toByte()),
            "large.svg" to ByteArray(MAX_SVG_BYTES + 1) { 'a'.code.toByte() },
        )
    private val icons = (svgs.keys + "gone.svg").associateWith { UserIcon(it, colored = it == "a.svg") }

    private var made = 0
    private val newFile = { "new${made++}.svg" }

    private fun run(
        icon: IconRef?,
        name: Words = Words.Default,
    ) = QuickEntry.Run(AppAction.NewTab, name, icon)

    @Test
    fun aLanguageTheAppDoesNotKnowGoesOutAsItIsAndComesInAsTheDevices() {
        for (code in listOf("ko", "zh-Hans", "zh-CN", "tlh", null)) {
            assertEquals(LanguageSection(code), languageSection(code))
        }
        assertEquals(LanguageSection(null), languageSection(""))
        assertEquals(AppLanguage.Listed.SimplifiedChinese, LanguageSection("zh-Hans").toLanguage())
        assertNull(LanguageSection("zh-Hans").unknownCode())
        assertEquals(AppLanguage.Device, LanguageSection(null).toLanguage())
        assertNull(LanguageSection(null).unknownCode())
        assertEquals(AppLanguage.Device, LanguageSection("tlh").toLanguage())
        assertEquals("tlh", LanguageSection("tlh").unknownCode())
    }

    @Test
    fun everyActionThatTakesKeysIsInTheSection() {
        val keys = Keybindings.DEFAULT.with(AppAction.NewTab, emptyList())
        val section = keys.toSection()
        assertEquals(AppAction.BINDABLE.map { it.id }.toSet(), section.actions.keys)
        assertEquals(emptyList<KeyToken>(), section.actions["new_tab"])
        assertEquals(keys, section.toKeybindings())
    }

    @Test
    fun aKeyHasTheNameOfTheAppAndOneItDoesNotHaveIsLeftOut() {
        fun token(key: String?) = KeyToken(ctrl = true, alt = false, extra = true, shift = false, key = key)
        assertEquals(KeyChord(ctrl = true, meta = true, key = "minus"), token("-").toChord())
        assertEquals(token("minus"), KeyChord(ctrl = true, meta = true, key = "minus").toToken())
        assertNull(token("f13").toChord())
        assertNull(token(null).toChord())
        val section = KeybindingsSection(mapOf("new_tab" to listOf(token("-"), token("minus"), token("f13"))))
        assertEquals(listOf(token("-").toChord()), section.toKeybindings()[AppAction.NewTab])
    }

    @Test
    fun everyKindOfButtonReadsBack() {
        val texts =
            GivenWords.entries.map(Words::Given) + Words.ActionName(AppAction.CloseMenu) + Words.Own("내 이름") +
                Words.Own("") + Words.Default
        val items = AppAction.entries.map { QuickEntry.Run(it) } + texts.map { run(null, it) }
        val menu = QuickEntry.Menu(7, items, Words.Own("menu"), Words.Own("note"), IconRef.Tasty("star"))
        val easy = EasyControls(listOf(menu, run(IconRef.Tasty("plus")), QuickEntry.Menu(1)))
        val written = easy.toSection { null }
        assertEquals(emptySet<String>(), written.leftOut)
        assertEquals(easy, written.section.toEasyControls(newFile).value)
        assertEquals(
            EasyControls.FIRST,
            EasyControls.FIRST
                .toSection { null }
                .section
                .toEasyControls(newFile)
                .value,
        )
    }

    @Test
    fun theSvgsInUseGoOutAndComeInUnderNewNames() {
        val easy =
            EasyControls(
                listOf(QuickEntry.Menu(1, listOf(run(IconRef.User("b.svg"))), icon = IconRef.User("a.svg"))),
                icons,
            )
        val section = easy.toSection(svgs::get).section
        assertEquals(listOf("a.svg", "b.svg"), section.icons.map { it.id })
        assertEquals(listOf(true, false), section.icons.map { it.colored })
        val read = section.toEasyControls(newFile)
        assertEquals(setOf("new0.svg", "new1.svg"), read.value.usedIcons())
        assertEquals(read.value.usedIcons(), read.value.icons.keys)
        for (svg in read.svgs) {
            val old = if (svg.icon.colored) "a.svg" else "b.svg"
            assertArrayEquals(svgs[old], svg.bytes)
            assertEquals(svg.icon, read.value.icons[svg.icon.file])
        }
        assertEquals(
            IconRef.User(
                read.svgs
                    .first { it.icon.colored }
                    .icon.file,
            ),
            read.value.buttons
                .single()
                .icon,
        )
    }

    @Test
    fun anSvgThatCannotBeInADocumentIsLeftOutAndTheButtonStays() {
        val files = listOf("a.svg", "latin.svg", "large.svg", "gone.svg", "unlisted.svg")
        val easy = EasyControls(listOf(QuickEntry.Menu(1, files.map { run(IconRef.User(it)) })), icons)
        val written = easy.toSection(svgs::get)
        assertEquals(setOf("latin.svg", "large.svg", "gone.svg", "unlisted.svg"), written.leftOut)
        assertEquals(listOf("a.svg"), written.section.icons.map { it.id })
        val menu = written.section.buttons?.single() as EasyControlEntry.Menu
        assertEquals(
            listOf(Icon.User("a.svg"), null, null, null, null),
            menu.items.map { (it as EasyControlEntry.Run).icon },
        )
        // The settings of the app are not changed.
        assertEquals(5, easy.usedIcons().size)
    }

    @Test
    fun noListOfButtonsIsTheFirstSetupAndAnEmptyOneHasNone() {
        assertEquals(EasyControls.FIRST, EasyControlsSection(null, emptyList()).toEasyControls(newFile).value)
        val none = EasyControlsSection(emptyList(), emptyList()).toEasyControls(newFile).value
        assertEquals(EasyControls(emptyList()), none)
    }

    @Test
    fun thePadReadsBackWithTheSvgsOfItsKeysOnly() {
        val pad =
            FloatingKeys(
                1,
                4,
                listOf(
                    PadKey(KeyChord(ctrl = true, key = "c"), IconRef.User("a.svg")),
                    null,
                    PadKey(KeyChord(key = "escape"), IconRef.Tasty("stop")),
                    PadKey(KeyChord(key = "up"), IconRef.User("gone.svg")),
                ),
            )
        val written = pad.toSection(icons, svgs::get)
        assertEquals(setOf("gone.svg"), written.leftOut)
        assertEquals(listOf("a.svg"), written.section.icons.map { it.id })
        val read = written.section.toFloatingKeys(newFile)
        assertEquals(UserIcon("new0.svg", colored = true), read.svgs.single().icon)
        val expected =
            pad
                .with(0, 0, PadKey(KeyChord(ctrl = true, key = "c"), IconRef.User("new0.svg")))
                .with(0, 3, PadKey(KeyChord(key = "up")))
        assertEquals(expected, read.value)
    }

    @Test
    fun aPadKeyTheAppDoesNotHaveLeavesItsCellEmpty() {
        val token = KeyToken(ctrl = false, alt = false, extra = false, shift = false, key = "f24")
        val section = KeyRemoteSection(1u, 1u, listOf(RemoteKey(token, Icon.App("star"))), emptyList())
        assertEquals(FloatingKeys(1, 1, listOf(null)), section.toFloatingKeys(newFile).value)
    }

    @Test
    fun aLayoutReadsBackUnderItsNameWithAnIdOfItsOwn() {
        val name = "긴 이름 ".repeat(20)
        val setups =
            listOf(
                LayoutSetup.of(),
                LayoutSetup.of(
                    mapOf(
                        Edge.Left to LayoutBay(true, BayWidth.Wide, listOf(BayWidget.Workspaces)),
                        Edge.Right to LayoutBay(false, BayWidth.Narrow, listOf(BayWidget.Logo)),
                        Edge.Bottom to LayoutBay(true, null, listOf(BayWidget.Buttons)),
                    ),
                    easy = false,
                    list = true,
                    pad = false,
                    place = PadPlace(PadAxis.Free(0.1234f), PadAxis.Start),
                ),
                LayoutSetup.of(mapOf(Edge.Top to LayoutBay(true), Edge.Left to LayoutBay(true, BayWidth.Medium))),
            )
        val layouts = setups.mapIndexed { index, setup -> Layout("$index", "$name$index", setup) }
        val section = layouts.toSection()
        val read = section.layouts.map { it.toLayout() }
        assertEquals(layouts.map { it.name to it.setup }, read.map { it.name to it.setup })
        assertEquals(3, read.map { it.id }.toSet().size)
        assertNotEquals(layouts.map { it.id }, read.map { it.id })
    }

    @Test
    fun textThatIsNotUtf8IsNoSvgText() {
        assertEquals("<svg>가</svg>", svgText(svgs.getValue("a.svg")))
        assertNull(svgText(svgs.getValue("latin.svg")))
        assertNull(svgText("<svg/>".toByteArray(Charsets.UTF_16)))
        assertNull(svgText(ByteArray(0)))
    }

    @Test
    fun anIconThatIsNotInTheSectionIsNone() {
        val entry = EasyControlEntry.Run("new_tab", null, Icon.User("x"))
        val stray = UserSvg("y", colored = false, svg = "<svg/>")
        val read = EasyControlsSection(listOf(entry), listOf(stray)).toEasyControls(newFile).value
        assertTrue(read.buttons.single() is QuickEntry.Run)
        assertNull(read.buttons.single().icon)
    }
}
