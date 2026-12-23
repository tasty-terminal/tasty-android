package dev.tasty.android.settings.transfer

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.BayWidth
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.GivenWords
import dev.tasty.android.settings.IconRef
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.Keybindings
import dev.tasty.android.settings.Layout
import dev.tasty.android.settings.LayoutBay
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.PadAxis
import dev.tasty.android.settings.PadKey
import dev.tasty.android.settings.PadPlace
import dev.tasty.android.settings.QuickEntry
import dev.tasty.android.settings.UserIcon
import dev.tasty.android.settings.Words
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_account.DocumentFailure
import uniffi.tasty_account.SaveInfo
import uniffi.tasty_account.SectionState
import uniffi.tasty_account.SettingsSection
import uniffi.tasty_account.ValueProblem
import uniffi.tasty_account.WriteFailure
import uniffi.tasty_account.limits

/** Settings written as a document and read back, and the documents the app cannot take. */
@RunWith(AndroidJUnit4::class)
class SettingsDocumentsTest {
    private val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 24 24\"><path d=\"M0 0h24v24z\"/></svg>"
    private val info = SaveInfo(appVersion = "1.2.3", unixSeconds = 60uL, deviceName = null, slotName = null)
    private val all = ExportedSection.entries.toSet()

    /** Settings with every value other than its default. */
    private val full =
        SettingsValues(
            language = AppLanguage.Listed.Korean,
            keys =
                AppAction.BINDABLE.foldIndexed(Keybindings.DEFAULT) { index, keys, action ->
                    keys.with(action, listOf(KeyChord(ctrl = true, alt = true, meta = true, key = "${'a' + index}")))
                },
            easy =
                EasyControls(
                    listOf(
                        QuickEntry.Run(AppAction.NewTab, Words.Own("새 탭"), IconRef.User("a.svg")),
                        QuickEntry.Menu(
                            3,
                            listOf(
                                QuickEntry.Run(AppAction.CloseMenu, Words.Given(GivenWords.Cancel)),
                                QuickEntry.Menu(4, name = Words.ActionName(AppAction.CloseTab)),
                            ),
                            Words.Own("m"),
                            Words.Own("n"),
                            IconRef.Tasty("list"),
                        ),
                    ),
                    mapOf("a.svg" to UserIcon("a.svg", colored = true), "b.svg" to UserIcon("b.svg", colored = false)),
                ),
            pad =
                FloatingKeys(
                    1,
                    2,
                    listOf(PadKey(KeyChord(shift = true, key = "minus"), IconRef.User("b.svg")), null),
                ),
            layouts =
                Layouts(
                    active =
                        listOf(
                            Layout(
                                "one",
                                "책상",
                                LayoutSetup.of(
                                    mapOf(
                                        Edge.Left to LayoutBay(true, BayWidth.Wide, listOf(BayWidget.Workspaces)),
                                        Edge.Right to LayoutBay(false, BayWidth.Narrow, listOf(BayWidget.Logo)),
                                        Edge.Top to LayoutBay(true),
                                        Edge.Bottom to LayoutBay(true, widgets = listOf(BayWidget.Buttons)),
                                    ),
                                    easy = false,
                                    list = true,
                                    pad = false,
                                    place = PadPlace(PadAxis.Free(0.3333f), PadAxis.Start),
                                ),
                            ),
                        ),
                    spare = listOf(Layout("two", "spare", LayoutSetup.of())),
                ),
        )

    private fun write(
        values: SettingsValues,
        chosen: Set<ExportedSection> = all,
        svg: (String) -> ByteArray? = { this.svg.toByteArray() },
    ) = SettingsDocuments.write(info, values, chosen, svg)

    private fun read(text: String) = SettingsDocuments.read(text.byteInputStream())

    private fun SettingsContents.state(name: String) = sections.single { it.name == name }.state

    private inline fun <reified T : SettingsSection> SettingsContents.values(): T =
        sections.firstNotNullOf { (it.state as? SectionState.Available)?.read?.section as? T }

    /** A document with one section of the desktop's, [body], under the name before its first dot. */
    private fun desktop(
        name: String,
        body: String,
        version: Int = 1,
    ) = """
        [tasty_export]
        format = "tasty-settings"
        version = $version
        created_at = "2026-12-23T09:30:00Z"

        [tasty_export.sections.$name]
        platform = "linux"
        app_version = "0.17.0"
        saved_at = "2026-12-23T09:30:00Z"
        schema = 1

        """.trimIndent() + body

    @Test
    fun everySettingReadsBack() {
        val written = write(full)
        assertEquals(emptyList<String>(), written.repaired)
        assertEquals(emptyList<RefusedSection>(), written.refused)
        assertEquals(emptySet<String>(), written.leftOut)
        val read = SettingsDocuments.read(written.bytes.inputStream())
        assertEquals("1970-01-01T00:01:00Z", read.header.createdAt)
        assertEquals(all.map { it.id }.toSet(), read.sections.map { it.name }.toSet())
        for (section in read.sections) {
            val state = section.state as SectionState.Available
            assertEquals(section.name, emptyList<Any>(), state.read.dropped + state.read.defaulted)
        }
        assertEquals(
            full.language,
            read
                .values<SettingsSection.Language>()
                .values
                .toLanguage(),
        )
        assertEquals(
            full.keys,
            read
                .values<SettingsSection.Keybindings>()
                .values
                .toKeybindings(),
        )
        val easy = read.values<SettingsSection.EasyControls>().values.toEasyControls { "a.svg" }
        assertEquals(full.easy.copy(icons = full.easy.icons - "b.svg"), easy.value)
        assertEquals(
            svg,
            easy.svgs
                .single()
                .bytes
                .decodeToString(),
        )
        val pad = read.values<SettingsSection.KeyRemote>().values.toFloatingKeys { "b.svg" }
        assertEquals(full.pad, pad.value)
        assertEquals(full.easy.icons["b.svg"], pad.svgs.single().icon)
        assertEquals(
            full.layouts.active.map { it.name to it.setup },
            read
                .values<SettingsSection.Layouts>()
                .values.layouts
                .map { it.toLayout() }
                .map { it.name to it.setup },
        )
    }

    @Test
    fun onlyTheChosenSectionsAreInTheDocument() {
        val bytes = write(full, setOf(ExportedSection.KeyRemote, ExportedSection.Language)).bytes
        assertEquals(
            setOf("language", "key_remote"),
            SettingsDocuments
                .read(bytes.inputStream())
                .sections
                .map { it.name }
                .toSet(),
        )
    }

    @Test
    fun aValueOutOfRangeIsRepairedInTheDocumentOnly() {
        val place = PadPlace(PadAxis.Free(1.5f), PadAxis.Start)
        val values = full.copy(layouts = Layouts(listOf(Layout("x", "x", LayoutSetup.of(place = place)))))
        val written = write(values)
        assertEquals(1, written.repaired.size)
        val read = SettingsDocuments.read(written.bytes.inputStream()).values<SettingsSection.Layouts>()
        assertEquals(
            PadAxis.Free(1f),
            read.values.layouts
                .single()
                .toLayout()
                .setup.place.x,
        )
        assertEquals(
            place,
            values.layouts.active
                .single()
                .setup.place,
        )
    }

    @Test
    fun aSectionThatCannotBeWrittenIsLeftOutWithItsReason() {
        val menu = { inside: QuickEntry -> QuickEntry.Menu(1, listOf(inside)) }
        var deep: QuickEntry = QuickEntry.Run(AppAction.NewTab)
        repeat(EasyControls.MAX_LEVEL + 1) { deep = menu(deep) }
        val written = write(full.copy(easy = EasyControls(listOf(deep))))
        val refused = written.refused.single()
        assertEquals(ExportedSection.EasyControls, refused.section)
        assertTrue(refused.path, refused.path.startsWith("easy_controls"))
        assertEquals(
            (all - ExportedSection.EasyControls).map { it.id }.toSet(),
            SettingsDocuments
                .read(written.bytes.inputStream())
                .sections
                .map { it.name }
                .toSet(),
        )
    }

    @Test
    fun anSvgIsTakenUpToTheLargestSizeAndADocumentToo() {
        assertEquals(MAX_SVG_BYTES.toULong(), limits().svgBytes)

        fun sized(size: Int) = svg.replace("><path", "><!--${"x".repeat(size - svg.length - 7)}--><path").toByteArray()
        assertEquals(MAX_SVG_BYTES, sized(MAX_SVG_BYTES).size)
        val easy = setOf(ExportedSection.EasyControls)
        val largest = write(full, easy) { sized(MAX_SVG_BYTES) }
        val section = SettingsDocuments.read(largest.bytes.inputStream()).values<SettingsSection.EasyControls>()
        assertEquals(
            MAX_SVG_BYTES,
            section.values.icons
                .single()
                .svg.length,
        )
        assertEquals(setOf("a.svg"), write(full, easy) { sized(MAX_SVG_BYTES + 1) }.leftOut)

        val icons = List(17) { "$it.svg" }
        val many =
            QuickEntry.Menu(1, icons.map { QuickEntry.Run(AppAction.NewTab, icon = IconRef.User(it)) })
        val heavy = full.copy(easy = EasyControls(listOf(many), icons.associateWith { UserIcon(it, false) }))
        assertThrows(WriteFailure.TooLarge::class.java) { write(heavy, easy) { sized(MAX_SVG_BYTES) } }
        val most = limits().documentBytes.toInt()
        val sound = write(full).bytes.decodeToString()
        val padded = sound + "#".repeat(most - sound.toByteArray().size)
        assertEquals(all.size, read(padded).sections.size)
        assertThrows(DocumentFailure.TooLarge::class.java) { read("$padded#") }
    }

    @Test
    fun aDocumentThatIsNotOneOrIsNewerIsRefused() {
        assertThrows(DocumentFailure.Syntax::class.java) { read("[tasty_export\n") }
        assertThrows(DocumentFailure.NotSettingsDocument::class.java) { read("a = 1\n") }
        assertThrows(DocumentFailure.NotUtf8::class.java) {
            SettingsDocuments.read(byteArrayOf(0xFF.toByte()).inputStream())
        }
        val newer =
            assertThrows(DocumentFailure.NewerVersion::class.java) {
                read(desktop("language", "[language]\n", version = 2))
            }
        assertEquals(2L, newer.found)
    }

    @Test
    fun aSectionOfTheDesktopIsNotOnThisPlatformAndAnUnknownOneIsUnreadable() {
        assertEquals(SectionState.NotOnThisPlatform, read(desktop("general", "[general]\n")).state("general"))
        val unknown = read(desktop("clouds", "[clouds]\n")).state("clouds") as SectionState.Unreadable
        assertEquals(ValueProblem.UnknownSection, unknown.problem)
        val keys = "[keybindings.actions]\nnew_tab = [\"ctrl+-\", \"ctrl+f1\"]\n"
        val state = read(desktop("keybindings", keys)).state("keybindings") as SectionState.Available
        val section = LibraryRules.filled((state.read.section as SettingsSection.Keybindings).values)
        assertEquals(
            listOf(KeyChord(ctrl = true, key = "minus"), KeyChord(ctrl = true, key = "f1")),
            section.toKeybindings()[AppAction.NewTab],
        )
    }

    @Test
    fun anSvgTheAppCannotDrawMakesItsSectionUnreadable() {
        // A path command there is none of is found only when the drawing is made.
        val path = svg.replace("M0", "M0 0b1 2M0")
        for (bad in listOf("<svg/>", "<b/>", "not xml", svg.replace("<path", "<text/><path"), path)) {
            val bytes = write(full, setOf(ExportedSection.EasyControls)) { bad.toByteArray() }.bytes
            val state = SettingsDocuments.read(bytes.inputStream()).state("easy_controls") as SectionState.Unreadable
            assertEquals(bad, ValueProblem.SvgRefused, state.problem)
        }
    }

    @Test
    fun aDefaultKeyThatTheDocumentGivesToAnotherActionIsLeftOut() {
        val default = Keybindings.DEFAULT[AppAction.NewTab]
        val received = Keybindings.DEFAULT.with(AppAction.RenameTab, default).toSection()
        val filled = LibraryRules.filled(received.copy(actions = received.actions - "new_tab")).toKeybindings()
        assertEquals(default, filled[AppAction.RenameTab])
        assertEquals(emptyList<KeyChord>(), filled[AppAction.NewTab])
        assertEquals(Keybindings.DEFAULT, LibraryRules.filled(received.copy(actions = emptyMap())).toKeybindings())
    }

    @Test
    fun theLibraryAndTheAppAgreeOnWhichLayoutsAreTheSame() {
        val logo = listOf(BayWidget.Logo, BayWidget.Workspaces)
        val base = LayoutSetup.of(mapOf(Edge.Left to LayoutBay(true, BayWidth.Wide, logo)))
        val setups =
            listOf(
                base,
                LayoutSetup.of(mapOf(Edge.Left to LayoutBay(true, BayWidth.Wide, logo.reversed()))),
                LayoutSetup.of(mapOf(Edge.Left to LayoutBay(true, null, logo))),
                LayoutSetup.of(mapOf(Edge.Left to LayoutBay(false, BayWidth.Wide, logo))),
                LayoutSetup.of(mapOf(Edge.Left to LayoutBay(false, BayWidth.Wide))),
                LayoutSetup.of(mapOf(Edge.Right to LayoutBay(true, BayWidth.Wide, logo))),
                base.with(easy = false),
                base.with(list = true),
                base.with(pad = false),
                base.with(place = PadPlace(PadAxis.Free(0.33334f), PadAxis.Start)),
                base.with(place = PadPlace(PadAxis.Free(0.33331f), PadAxis.Start)),
                base.with(place = PadPlace(PadAxis.Free(0.3334f), PadAxis.Start)),
                base.with(place = PadPlace(PadAxis.Free(0f), PadAxis.Start)),
                base.with(place = PadPlace(PadAxis.Start, PadAxis.Start)),
            )
        for (one in setups) {
            for (other in setups) {
                val received = listOf(Layout("a", "received", one)).toSection()
                val addition = LibraryRules.addition(received, listOf(Layout("b", "here", other)))
                assertEquals("$one and $other", one == other, addition.add.isEmpty())
                assertEquals(if (one == other) 1uL else 0uL, addition.skipped)
            }
        }
    }
}
