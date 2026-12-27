package dev.tasty.android.settings.transfer

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.Keybindings
import dev.tasty.android.settings.LanguageSetting
import dev.tasty.android.settings.QuickEntry
import dev.tasty.android.settings.StoredSettings
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_account.DocumentFailure
import uniffi.tasty_account.Platform

/** Documents of the settings, new ones and over another, and what the other one loses. */
@RunWith(AndroidJUnit4::class)
class DocumentMakerTest {
    private val stored = StoredSettings("document_maker_test")
    private val all = ExportedSection.entries.toSet()
    private val keysOnly = setOf(ExportedSection.Keybindings)
    private val slot = SAVED.copy(deviceName = "phone", slotName = "home")

    /** A document of desktop apps, with a comment, a section the app does not use and values it does not know. */
    private val desktop =
        "# kept\n" +
            desktopDocument("language", "[language]\ncode = \"de\"   # as written") +
            desktopSection("theme", "[theme]\nname   = \"dusk\" # mine", platform = "windows") +
            desktopSection(
                "keybindings",
                "[keybindings.actions]\nnew_tab = [\"alt+t\"]\nlater_action = [\"alt+l\"]",
                platform = "macos",
            )

    private lateinit var settings: AppSettings
    private lateinit var imports: SettingsImport
    private lateinit var maker: DocumentMaker

    @Before
    fun settle() {
        stored.clear()
        settings = AppSettings(Disk(stored.prefs), stored.icons)
        settings.saveKeys(Keybindings.DEFAULT.with(AppAction.NewTab, listOf(KeyChord(key = "f5"))))
        imports = SettingsImport(settings, LanguageSetting(Store("en"), null))
        maker = DocumentMaker(settings, imports)
    }

    @After
    fun clear() = stored.clear()

    private fun refuseEasyControls() {
        var deep: QuickEntry = QuickEntry.Run(AppAction.NewTab)
        repeat(EasyControls.MAX_LEVEL + 1) { deep = QuickEntry.Menu(1, listOf(deep)) }
        settings.updateEasy { EasyControls(listOf(deep)) }
    }

    private fun Made.sound() = checkNotNull(document) { "not made: $problem" }

    private fun losses(
        text: String,
        written: Collection<ExportedSection> = all,
    ) = maker.losses(text.toByteArray(), written.toList())

    @Test
    fun aNewDocumentHasThePickedSections() {
        val made = maker.make(SAVED, all).sound()
        val expected = SettingsDocuments.write(SAVED, imports.values(), all, settings::iconBytes)
        assertArrayEquals(expected.bytes, made.bytes)
        assertEquals(ExportedSection.entries.toList(), made.written)
        assertEquals(LeftOut.NONE, made.left)
        assertEquals(keysOnly.toList(), maker.make(SAVED, keysOnly).sound().written)
    }

    @Test
    fun aSectionThatCannotBeWrittenIsNotAmongTheWritten() {
        refuseEasyControls()
        for (over in listOf(null, desktop.toByteArray())) {
            val made = maker.make(SAVED, all, over).sound()
            assertEquals(ExportedSection.entries - ExportedSection.EasyControls, made.written)
            assertEquals(listOf(ExportedSection.EasyControls), made.left.refused)
        }
    }

    @Test
    fun anOverwriteChangesOnlyThePickedSections() {
        val made = maker.make(slot, keysOnly, desktop.toByteArray()).sound()
        val text = made.bytes.decodeToString()
        assertEquals(keysOnly.toList(), made.written)
        assertTrue(text, text.startsWith("# kept\n"))
        val kept =
            listOf(
                "[language]\ncode = \"de\"   # as written\n",
                "[theme]\nname   = \"dusk\" # mine\n",
            )
        for (part in kept) assertTrue("$part is not in\n$text", part in text)
        assertFalse(text, "later_action" in text)
        val read = SettingsDocuments.read(made.bytes.inputStream())
        assertEquals("phone", read.header.deviceName)
        assertEquals("home", read.header.slotName)
        val writers = read.sections.associate { it.name to it.provenance.platform }
        val expected =
            mapOf("language" to Platform.LINUX, "theme" to Platform.WINDOWS, "keybindings" to Platform.ANDROID)
        assertEquals(expected, writers)
        val fresh = maker.make(slot, keysOnly).sound()
        val state =
            SettingsDocuments
                .read(fresh.bytes.inputStream())
                .sections
                .single()
                .state
        assertEquals(state, read.sections.single { it.name == "keybindings" }.state)
    }

    @Test
    fun anOverwriteThatCannotBeMadeSaysWhy() {
        val broken = maker.make(slot, all, "a = 1\n".toByteArray())
        assertNull(broken.document)
        assertTrue("${broken.problem}", broken.problem is ExportProblem.NotMade)
        refuseEasyControls()
        val nothing = maker.make(slot, setOf(ExportedSection.EasyControls), desktop.toByteArray())
        assertNull(nothing.document)
        assertEquals(ExportProblem.NothingLeft, nothing.problem)
    }

    @Test
    fun theLossesAreThoseOfTheSectionsOtherPlatformsWrote() {
        val text =
            desktop +
                desktopSection("layouts", "[layouts]", schema = 9, platform = "windows") +
                desktopSection("key_remote", "[key_remote]", platform = "android")
        val losses = losses(text)
        val lines =
            setOf(
                LostLine(ExportedSection.Language, Platform.LINUX, LostCount.None),
                LostLine(ExportedSection.Keybindings, Platform.MACOS, LostCount.Values(1)),
                LostLine(ExportedSection.Layouts, Platform.WINDOWS, LostCount.Unknown),
            )
        assertEquals(lines, losses.lines.toSet())
        assertEquals(lines.size, losses.lines.size)
        assertEquals(listOf("language", "theme", "keybindings", "layouts", "key_remote"), losses.sections)
        // What is not replaced loses nothing.
        val one = losses(text, setOf(ExportedSection.Language))
        assertEquals(listOf(LostCount.None), one.lines.map { it.count })
        assertEquals(losses.sections, one.sections)
    }

    @Test
    fun valuesWithoutAPathInTheListAreCountedToo() {
        val actions = List(300) { "later_$it = [\"alt+l\"]" }.joinToString("\n")
        val losses = losses(desktopDocument("keybindings", "[keybindings.actions]\n$actions"))
        assertEquals(listOf(LostCount.Values(300)), losses.lines.map { it.count })
    }

    @Test
    fun whatIsNoDocumentHasNoLosses() {
        assertThrows(DocumentFailure.NotSettingsDocument::class.java) { losses("a = 1\n") }
    }
}
