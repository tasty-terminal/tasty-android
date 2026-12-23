package dev.tasty.android.settings.transfer

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.IconRef
import dev.tasty.android.settings.KeptLanguage
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.Keybindings
import dev.tasty.android.settings.LanguageDevice
import dev.tasty.android.settings.LanguageSetting
import dev.tasty.android.settings.LanguageStore
import dev.tasty.android.settings.Layout
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.PadKey
import dev.tasty.android.settings.QuickEntry
import dev.tasty.android.settings.SettingsKey
import dev.tasty.android.settings.StoredSettings
import dev.tasty.android.settings.SystemLanguage
import dev.tasty.android.settings.UserIcon
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_account.LanguageSection
import uniffi.tasty_account.ReadSection
import uniffi.tasty_account.SettingsSection
import java.io.File

/** An import is applied as a whole or not at all, wherever it fails and wherever the app ends. */
@RunWith(AndroidJUnit4::class)
class ImportApplyTest {
    private val stored = StoredSettings("import_apply_test")
    private val disk = Disk(stored.prefs)
    private val store = Store("en")
    private val system = System("en")
    private val all = ExportedSection.entries.toSet()
    private val svg = "<svg/>".toByteArray()

    private val received =
        listOf(
            read(SettingsSection.Language(LanguageSection("ko"))),
            read(
                SettingsSection.Keybindings(
                    Keybindings.DEFAULT.with(AppAction.NewTab, listOf(KeyChord(key = "f5"))).toSection(),
                ),
            ),
            read(
                SettingsSection.EasyControls(
                    EasyControls(
                        listOf(QuickEntry.Menu(1, listOf(run("x")))),
                        mapOf("x" to UserIcon("x", colored = true)),
                    ).toSection { svg }.section,
                ),
            ),
            read(
                SettingsSection.KeyRemote(
                    FloatingKeys(1, 1, listOf(PadKey(KeyChord(key = "up")))).toSection(emptyMap()) { null }.section,
                ),
            ),
            read(SettingsSection.Layouts(listOf(Layout("", "new", LayoutSetup.of(list = true))).toSection())),
        )

    private fun read(section: SettingsSection) = ReadSection(section, emptyList(), emptyList())

    private fun run(file: String) = QuickEntry.Run(AppAction.NewTab, icon = IconRef.User(file))

    /** The preferences, whose disk refuses each commit [fails] names by its number, from 1. */
    private class Disk(
        private val prefs: SharedPreferences,
    ) : SharedPreferences by prefs {
        var commits = 0
        var fails: (Int) -> Boolean = { false }

        override fun edit(): SharedPreferences.Editor = Edit(prefs.edit())

        private inner class Edit(
            private val editor: SharedPreferences.Editor,
        ) : SharedPreferences.Editor by editor {
            override fun putString(
                key: String,
                value: String?,
            ): SharedPreferences.Editor = apply { editor.putString(key, value) }

            // As the platform does it: what the disk refuses is in memory all the same.
            override fun commit(): Boolean = editor.commit() && !fails(++commits)
        }
    }

    private class Store(
        var value: String?,
    ) : LanguageStore {
        var refuses: (String?) -> Boolean = { false }

        override fun read(): String? = value

        override fun write(value: String?) {
            this.value = value
        }

        override fun writeNow(value: String?): Boolean {
            this.value = value
            return !refuses(value)
        }

        override fun setAside(value: String) = write(null)
    }

    private class System(
        var tags: String,
    ) : SystemLanguage {
        var refuses: (String) -> Boolean = { false }

        override fun read(): String = tags

        override fun write(tags: String) {
            check(!refuses(tags)) { "the system refused $tags" }
            this.tags = tags
        }
    }

    private lateinit var settings: AppSettings
    private lateinit var before: Map<SettingsKey, String?>
    private lateinit var oldIcon: String

    @Before
    fun settle() {
        stored.clear()
        settings = AppSettings(disk, stored.icons)
        oldIcon = settings.addIcon(svg, colored = false).file
        settings.updateEasy { it.copy(buttons = listOf(run(oldIcon))) }
        settings.updateLayouts { Layouts(listOf(Layout("1", "desk", LayoutSetup.of()))) }
        settings.keyDraft.value = Keybindings.DEFAULT
        before = texts()
    }

    @After
    fun clear() = stored.clear()

    private fun texts() = SettingsKey.entries.associateWith(settings::text)

    private fun files() =
        stored.icons
            .list()
            .orEmpty()
            .toSet()

    /** An import on a system with a language setting of its own ([system]), or on one before Android 13. */
    private fun import(
        withSystem: Boolean = true,
        of: AppSettings = settings,
    ) = SettingsImport(of, LanguageSetting(store, if (withSystem) system else null))

    /** The settings the next start of the app reads, and what it does with an import that is pending. */
    private fun nextStart(withSystem: Boolean = true): AppSettings =
        stored.read().also { import(withSystem, it).finish() }

    private fun assertApplied(settings: AppSettings) {
        assertEquals(listOf(KeyChord(key = "f5")), settings.keys.value[AppAction.NewTab])
        assertEquals(
            listOf("new"),
            settings.layouts.value.spare
                .map { it.name },
        )
        assertEquals(1, settings.pad.value.rows)
        assertTrue(files().containsAll(settings.easy.value.usedIcons()))
        assertEquals(
            1,
            settings.easy.value
                .usedIcons()
                .size,
        )
        assertTrue(oldIcon !in settings.easy.value.usedIcons())
        assertNull(settings.text(SettingsKey.ImportPending))
    }

    private fun assertBefore(settings: AppSettings) {
        assertEquals(before, SettingsKey.entries.associateWith(settings::text))
        assertEquals(setOf(oldIcon), files())
        assertEquals(
            stored
                .read()
                .easy.value,
            settings.easy.value,
        )
        assertEquals(Keybindings.DEFAULT, settings.keys.value)
        assertEquals(0, settings.layouts.value.spare.size)
        assertEquals("en", store.value)
    }

    @Test
    fun anImportIsAppliedWithTheLanguageOfTheSystem() {
        val result = import().apply(received, all) as ImportResult.Applied
        assertEquals(false, result.remake)
        assertEquals(all, result.plan.changes.keys)
        assertEquals("ko", system.tags)
        assertNull(store.value)
        assertNull(settings.keyDraft.value)
        assertApplied(settings)
        assertApplied(stored.read())
        assertEquals(settings.easy.value.usedIcons(), files())
    }

    @Test
    fun anImportIsAppliedWithTheLanguageOfTheApp() {
        val result = import(withSystem = false).apply(received, all) as ImportResult.Applied
        assertEquals(true, result.remake)
        assertEquals("ko", store.value)
        assertEquals("en", system.tags)
        assertApplied(settings)
        val again = import(withSystem = false).apply(received, setOf(ExportedSection.Language)) as ImportResult.Applied
        assertEquals(false, again.remake)
    }

    @Test
    fun whatIsNotChosenStays() {
        val result = import().apply(received, setOf(ExportedSection.KeyRemote))
        assertTrue(result is ImportResult.Applied)
        assertEquals(before - SettingsKey.KeyRemote, texts() - SettingsKey.KeyRemote)
        assertEquals("en", system.tags)
        assertEquals("en", store.value)
        assertNotNull(settings.keyDraft.value)
    }

    @Test
    fun aChangeMadeAfterThePlanIsKept() {
        val import = import()
        import.plan(received, all)
        settings.updateLayouts { it.withSpares(listOf(Layout("2", "late", LayoutSetup.of(easy = false)))) }
        assertTrue(import.apply(received, all) is ImportResult.Applied)
        assertEquals(
            listOf("new", "late"),
            settings.layouts.value.spare
                .map { it.name },
        )
    }

    @Test
    fun anSvgThatCannotBeWrittenChangesNothing() {
        // A file where the folder should be.
        val folder = File(stored.icons, "taken").apply { writeText("") }
        val blocked = AppSettings(disk, folder)
        assertEquals(ImportResult.NotApplied, import(of = blocked).apply(received, all))
        folder.delete()
        assertBefore(settings)
        assertEquals("en", system.tags)
    }

    @Test
    fun settingsTheDiskRefusesChangeNothing() {
        disk.fails = { it == 1 }
        assertEquals(ImportResult.NotApplied, import().apply(received, all))
        assertBefore(settings)
        assertEquals("en", system.tags)
        assertNotNull(settings.keyDraft.value)
    }

    @Test
    fun aLanguageTheSystemRefusesPutsEverythingBack() {
        system.refuses = { it == "ko" }
        assertEquals(ImportResult.NotApplied, import().apply(received, all))
        assertBefore(settings)
        assertEquals("en", system.tags)
        assertBefore(stored.read())
    }

    @Test
    fun aLanguageTheStoreRefusesPutsEverythingBack() {
        store.refuses = { it == "ko" }
        assertEquals(ImportResult.NotApplied, import(withSystem = false).apply(received, all))
        assertBefore(settings)
    }

    @Test
    fun whatCannotBePutBackNowIsPutBackAtTheNextStart() {
        store.refuses = { true }
        assertEquals(ImportResult.Unfinished, import(withSystem = false).apply(received, all))
        assertNotNull(settings.text(SettingsKey.ImportPending))
        assertEquals(Keybindings.DEFAULT, settings.keys.value)
        // The store has the old value in memory, and its disk is asked again only for another one.
        store.value = "ko"
        store.refuses = { false }
        assertBefore(nextStart(withSystem = false))
    }

    @Test
    fun whenTheDiskRefusesTheWayBackTheImportIsUnfinished() {
        store.refuses = { it == "ko" }
        disk.fails = { it >= 2 }
        assertEquals(ImportResult.Unfinished, import(withSystem = false).apply(received, all))
        assertNotNull(settings.text(SettingsKey.ImportPending))
        // What is in effect is what the preferences have, so the next change does not mix the two.
        assertEquals(Keybindings.DEFAULT, settings.keys.value)
        assertEquals("en", store.value)
        assertBefore(nextStart(withSystem = false))
    }

    @Test
    fun anImportWhoseEndTheDiskRefusesEndsAtTheNextStart() {
        disk.fails = { it >= 2 }
        assertEquals(ImportResult.Unfinished, import().apply(received, all))
        assertNotNull(settings.text(SettingsKey.ImportPending))
        assertEquals("ko", system.tags)
        assertApplied(nextStart())
    }

    @Test
    fun theNextImportEndsTheOneBeforeItFirst() {
        disk.fails = { it >= 2 }
        assertEquals(ImportResult.Unfinished, import().apply(received, all))
        assertEquals(ImportResult.Unfinished, import().apply(received, all))
        disk.fails = { false }
        val result = import().apply(received, all) as ImportResult.Applied
        assertEquals(
            0,
            result.plan.changes.values
                .sum(),
        )
        assertApplied(settings)
    }

    /** Leaves the stored settings as an app does that ends once they are written, before the language is set. */
    private fun endAfterWriting() {
        val ends =
            object : LanguageStore by store {
                override fun writeNow(value: String?): Boolean = error("the app ends")
            }
        val import = SettingsImport(settings, LanguageSetting(ends, null))
        assertThrows(IllegalStateException::class.java) { import.apply(received, all) }
    }

    @Test
    fun anAppThatEndedBeforeTheLanguageWasSetGoesOnAtTheNextStart() {
        endAfterWriting()
        assertEquals("en", store.value)
        assertApplied(nextStart(withSystem = false))
        assertEquals("ko", store.value)
    }

    @Test
    fun aStartThatCannotSetTheLanguagePutsEverythingBack() {
        endAfterWriting()
        store.refuses = { it == "ko" }
        assertBefore(nextStart(withSystem = false))
    }

    /** The user chooses [choice] in the app. */
    private fun choose(
        choice: AppLanguage,
        withSystem: Boolean,
    ) {
        val import = import(withSystem)
        LanguageSetting(store, if (withSystem) system else null) { import.languageChosen() }.choose(choice)
    }

    /** An import that is all in effect, and whose note only the disk did not let go. */
    private fun leaveTheNote(withSystem: Boolean) {
        disk.fails = { it == 2 }
        assertEquals(ImportResult.Unfinished, import(withSystem).apply(received, all))
        assertNotNull(settings.text(SettingsKey.ImportPending))
        assertEquals("ko", if (withSystem) system.tags else store.value)
    }

    private val late = Keybindings.DEFAULT.with(AppAction.NewTab, listOf(KeyChord(key = "f6")))

    /**
     * Saves other keys, starts the app again and checks that [language] is set still, and that the
     * keys and the imported settings are there.
     */
    private fun assertLaterChangeStays(
        withSystem: Boolean,
        language: String?,
    ) {
        settings.saveKeys(late)
        val next = nextStart(withSystem)
        assertEquals(language, if (withSystem) system.tags else store.value)
        assertEquals(late, next.keys.value)
        assertEquals(1, next.pad.value.rows)
        assertEquals(
            listOf("new"),
            next.layouts.value.spare
                .map { it.name },
        )
        assertEquals(next.easy.value.usedIcons(), files())
        assertNull(next.text(SettingsKey.ImportPending))
    }

    @Test
    fun aLanguageChosenAfterAnImportWithoutItsEndStays() {
        for (choice in listOf(AppLanguage.Listed.Japanese, AppLanguage.Listed.English, AppLanguage.Device)) {
            clear()
            system.tags = "en"
            store.value = "en"
            disk.commits = 0
            settle()
            leaveTheNote(withSystem = true)
            choose(choice, withSystem = true)
            assertLaterChangeStays(withSystem = true, choice.stored.orEmpty())
        }
    }

    @Test
    fun aLanguageOfTheAppChosenAfterAnImportWithoutItsEndStays() {
        for (choice in listOf(AppLanguage.Listed.Japanese, AppLanguage.Listed.English, AppLanguage.Device)) {
            clear()
            store.value = "en"
            disk.commits = 0
            settle()
            leaveTheNote(withSystem = false)
            choose(choice, withSystem = false)
            assertLaterChangeStays(withSystem = false, choice.stored)
        }
    }

    @Test
    fun aLanguageSetOnTheSystemsScreenAfterAnImportWithoutItsEndStays() {
        for (tags in listOf("ja-JP", "en", "")) {
            clear()
            system.tags = "en"
            store.value = "en"
            disk.commits = 0
            settle()
            leaveTheNote(withSystem = true)
            system.tags = tags
            assertLaterChangeStays(withSystem = true, tags)
        }
    }

    @Test
    fun aSystemThatRefusesTheImportedLanguageLaterDoesNotUndoLaterChanges() {
        leaveTheNote(withSystem = true)
        system.tags = "ja"
        system.refuses = { it == "ko" }
        assertLaterChangeStays(withSystem = true, "ja")
    }

    @Test
    fun theNextImportLeavesALanguageChosenSinceTheOneBeforeIt() {
        leaveTheNote(withSystem = true)
        choose(AppLanguage.Listed.Japanese, withSystem = true)
        assertTrue(import().apply(received, setOf(ExportedSection.KeyRemote)) is ImportResult.Applied)
        assertEquals("ja", system.tags)
    }

    @Test
    fun aLanguageChosenWhileTheOldOneIsNotBackStays() {
        store.refuses = { true }
        assertEquals(ImportResult.Unfinished, import(withSystem = false).apply(received, all))
        store.refuses = { false }
        // The language of the import, which the way back would take away.
        choose(AppLanguage.Listed.Korean, withSystem = false)
        settings.saveKeys(late)
        val next = nextStart(withSystem = false)
        assertEquals("ko", store.value)
        assertEquals(late, next.keys.value)
        assertEquals(0, next.layouts.value.spare.size)
        assertNull(next.text(SettingsKey.ImportPending))
    }

    @Test
    fun aLanguageSetOnTheSystemsScreenBeforeTheNextStartStays() {
        val note =
            PendingImport(before - SettingsKey.ImportPending, language("en"), language("ko"), emptyList(), undo = false)
        for (undo in listOf(false, true)) {
            system.tags = "ja-JP"
            settings.saveKeys(late)
            settings.commit(mapOf(SettingsKey.ImportPending to note.copy(undo = undo).text()))
            val next = nextStart()
            assertEquals("ja-JP", system.tags)
            assertEquals(late, next.keys.value)
            assertNull(next.text(SettingsKey.ImportPending))
        }
    }

    private fun language(tags: String) = KeptLanguage(tags, null)

    @Test
    fun choosingALanguageOnThisDeviceTellsThePendingImport() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = AppSettings.of(context)
        LanguageDevice.reset()
        try {
            val setting = LanguageSetting.of(context)
            val undoing =
                PendingImport(
                    emptyMap(),
                    setting.kept(AppLanguage.Listed.English),
                    setting.kept(AppLanguage.Listed.Korean),
                    emptyList(),
                    undo = true,
                )
            app.commit(mapOf(SettingsKey.ImportPending to undoing.text()))
            setting.choose(AppLanguage.Listed.Korean)
            SettingsImport.finishPending(context)
            assertEquals(AppLanguage.Listed.Korean, setting.current())
            assertEquals(false, AppSettings.importPending(context))
        } finally {
            app.commit(mapOf(SettingsKey.ImportPending to null))
            LanguageDevice.reset()
        }
    }

    @Test
    fun aNoteThatCannotBeReadIsTakenAwayAndTheSettingsStay() {
        import().apply(received, all)
        stored.prefs.edit(commit = true) { putString(SettingsKey.ImportPending.id, "{\"undo\":true}") }
        assertApplied(nextStart())
    }

    @Test
    fun theNoteReadsBack() {
        val full =
            PendingImport(
                texts = mapOf(SettingsKey.Layouts to "{}", SettingsKey.KeyRemote to null),
                before = KeptLanguage(null, "en"),
                after = KeptLanguage("", null),
                files = listOf("a.svg", "b.svg"),
                undo = true,
            )
        assertEquals(full, PendingImport.of(full.text()))
        assertEquals(full.copy(languageDone = true), PendingImport.of(full.copy(languageDone = true).text()))
        val short = PendingImport(emptyMap(), null, null, emptyList(), undo = false)
        assertEquals(short, PendingImport.of(short.text()))
        assertNull(PendingImport.of("not json"))
        assertNull(PendingImport.of("{}"))
    }

    @Test
    fun theLanguageOfThisDeviceIsSetAndReadBack() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        LanguageDevice.reset()
        try {
            val import = SettingsImport(settings, LanguageSetting.of(context))
            val result = import.apply(received, setOf(ExportedSection.Language)) as ImportResult.Applied
            assertEquals(Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU, result.remake)
            assertEquals(AppLanguage.Listed.Korean, LanguageSetting.of(context).current())
            assertEquals(LanguageDevice.system?.read() ?: LanguageDevice.store.read(), "ko")
        } finally {
            LanguageDevice.reset()
        }
    }

    @Test
    fun theStartOfTheAppEndsWhatIsPending() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        assertEquals(false, AppSettings.importPending(context))
        prefs.edit(commit = true) { putString(SettingsKey.ImportPending.id, "not json") }
        assertTrue(AppSettings.importPending(context))
        SettingsImport.finishPending(context)
        assertEquals(false, AppSettings.importPending(context))
    }
}
