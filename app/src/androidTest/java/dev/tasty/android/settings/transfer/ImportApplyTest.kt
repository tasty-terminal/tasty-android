package dev.tasty.android.settings.transfer

import android.content.Context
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

    /** Applies [chosen] as the page would that was drawn just now. */
    private fun SettingsImport.apply(
        received: List<ReadSection>,
        chosen: Set<ExportedSection>,
    ) = apply(received, chosen, items(received))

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
    fun aChangeMadeAfterTheListThatChangesNothingInItIsKept() {
        val import = import()
        val shown = import.items(received)
        settings.updateLayouts { it.withSpares(listOf(Layout("2", "late", LayoutSetup.of(easy = false)))) }
        assertTrue(import.apply(received, all, shown) is ImportResult.Applied)
        assertEquals(
            listOf("new", "late"),
            settings.layouts.value.spare
                .map { it.name },
        )
    }

    @Test
    fun whatIsNoLongerWhatWasShownIsNotApplied() {
        val import = import()
        val changes =
            mapOf(
                ExportedSection.Language to { system.tags = "ja" },
                ExportedSection.Layouts to
                    { settings.updateLayouts { it.withSpares(listOf(Layout("2", "x", LayoutSetup.of(list = true)))) } },
                ExportedSection.Keybindings to { settings.keyDraft.value = null },
                ExportedSection.EasyControls to { settings.updateEasy { it.copy(buttons = emptyList()) } },
                ExportedSection.KeyRemote to { settings.updatePad { it.copy(rows = 1, keys = it.keys.take(it.cols)) } },
            )
        for ((section, change) in changes) {
            val shown = import.items(received)
            change()
            val now = texts()
            val others = import.apply(received, all, shown) as ImportResult.Updated
            assertEquals(listOf(section), others.changed)
            assertEquals(import.items(received), others.items)
            assertEquals(false, others.earlierCancelled)
            assertEquals(now, texts())
        }
        assertEquals("ja", system.tags)
        assertTrue(import.apply(received, all) is ImportResult.Applied)
    }

    @Test
    fun aChangeInASectionThatIsNotChosenDoesNotStopTheOthers() {
        val import = import()
        val shown = import.items(received)
        settings.saveKeys(late)
        val chosen = all - ExportedSection.Keybindings
        assertEquals(ImportResult.Applied(false, false), import.apply(received, chosen, shown))
        assertEquals(late, settings.keys.value)
        assertNotNull(settings.keyDraft.value)
    }

    @Test
    fun theSameListIsMadeAgainWhateverItsFilesAndLayoutsAreCalled() {
        val import = import()
        assertEquals(import.items(received), import.items(received))
        // The same drawing in a file of another name.
        val shown = import.items(received)
        val again = settings.addIcon(svg, colored = false).file
        settings.updateEasy { it.copy(buttons = listOf(run(again))) }
        assertEquals(shown, import.items(received))
    }

    @Test
    fun anSvgThatCannotBeWrittenChangesNothing() {
        // A file where the folder should be.
        val folder = File(stored.icons, "taken").apply { writeText("") }
        val blocked = AppSettings(disk, folder)
        assertEquals(NOT_APPLIED, import(of = blocked).apply(received, all))
        folder.delete()
        assertBefore(settings)
        assertEquals("en", system.tags)
    }

    @Test
    fun settingsTheDiskRefusesChangeNothing() {
        disk.fails = { it == 1 }
        assertEquals(NOT_APPLIED, import().apply(received, all))
        assertBefore(settings)
        assertEquals("en", system.tags)
        assertNotNull(settings.keyDraft.value)
    }

    @Test
    fun aLanguageTheSystemRefusesPutsEverythingBack() {
        system.refuses = { it == "ko" }
        assertEquals(NOT_APPLIED, import().apply(received, all))
        assertBefore(settings)
        assertEquals("en", system.tags)
        assertBefore(stored.read())
    }

    @Test
    fun aLanguageTheStoreRefusesPutsEverythingBack() {
        store.refuses = { it == "ko" }
        assertEquals(NOT_APPLIED, import(withSystem = false).apply(received, all))
        assertBefore(settings)
    }

    @Test
    fun whatCannotBePutBackNowIsPutBackAtTheNextStart() {
        store.refuses = { true }
        assertEquals(UNFINISHED, import(withSystem = false).apply(received, all))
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
        assertEquals(UNFINISHED, import(withSystem = false).apply(received, all))
        assertNotNull(settings.text(SettingsKey.ImportPending))
        // What is in effect is what the preferences have, so the next change does not mix the two.
        assertEquals(Keybindings.DEFAULT, settings.keys.value)
        assertEquals("en", store.value)
        assertBefore(nextStart(withSystem = false))
    }

    @Test
    fun anImportWhoseEndTheDiskRefusesEndsAtTheNextStart() {
        disk.fails = { it >= 2 }
        assertEquals(UNFINISHED, import().apply(received, all))
        // It is all in effect, so the edits it replaced are gone already.
        assertNull(settings.keyDraft.value)
        assertNotNull(settings.text(SettingsKey.ImportPending))
        assertEquals("ko", system.tags)
        assertApplied(nextStart())
    }

    @Test
    fun theNextImportEndsTheOneBeforeItFirst() {
        disk.fails = { it >= 2 }
        assertEquals(UNFINISHED, import().apply(received, all))
        settings.keyDraft.value = late
        assertEquals(ImportResult.NotStarted(remake = false), import().apply(received, all))
        assertEquals(late, settings.keyDraft.value)
        disk.fails = { false }
        assertEquals(ImportResult.Applied(earlierCancelled = false, remake = false), import().apply(received, all))
        assertApplied(settings)
    }

    @Test
    fun tryingAgainEndsAnImportForward() {
        disk.fails = { it in 2..5 }
        assertEquals(UNFINISHED, import().apply(received, all))
        settings.keyDraft.value = late
        assertEquals(ImportEnd(ImportEnd.How.Pending, remake = false), import().finish())
        assertEquals(ImportEnd(ImportEnd.How.Completed, remake = false), import().finish())
        assertApplied(settings)
        // Edits begun since the import are not its to drop.
        assertEquals(late, settings.keyDraft.value)
        assertEquals(ImportEnd(ImportEnd.How.None, remake = false), import().finish())
    }

    /** An import that failed and could not be put back either. */
    private fun leaveTheWayBack() {
        store.refuses = { it == "ko" }
        disk.fails = { it >= 2 }
        assertEquals(UNFINISHED, import(withSystem = false).apply(received, all))
        assertNotNull(settings.text(SettingsKey.ImportPending))
        assertNotNull(settings.keyDraft.value)
    }

    @Test
    fun tryingAgainEndsAnImportBack() {
        leaveTheWayBack()
        assertEquals(ImportEnd.How.Pending, import(withSystem = false).finish().how)
        settings.saveKeys(late)
        disk.fails = { false }
        assertEquals(ImportEnd(ImportEnd.How.Undone, remake = false), import(withSystem = false).finish())
        assertNull(settings.text(SettingsKey.ImportPending))
        assertNotNull(settings.keyDraft.value)
        // Keys saved in between stay.
        assertEquals(late, settings.keys.value)
    }

    @Test
    fun theNextImportSaysThatItPutTheOneBeforeItBack() {
        leaveTheWayBack()
        disk.fails = { false }
        store.refuses = { false }
        val applied = ImportResult.Applied(earlierCancelled = true, remake = true)
        assertEquals(applied, import(withSystem = false).apply(received, all))
        assertApplied(settings)
    }

    @Test
    fun whateverBecomesOfTheNextImportItSaysThatTheOneBeforeItWasPutBack() {
        leaveTheWayBack()
        disk.fails = { false }
        assertEquals(ImportResult.NotApplied(true, false), import(withSystem = false).apply(received, all))
        assertBefore(settings)
        settle()
        disk.commits = 0
        leaveTheWayBack()
        // The first commit of the next one takes the note of this one away, and the second writes the settings.
        disk.commits = 0
        disk.fails = { it >= 3 }
        assertEquals(ImportResult.Unfinished(true, false), import(withSystem = false).apply(received, all))
        settle()
        disk.fails = { false }
        disk.commits = 0
        leaveTheWayBack()
        disk.fails = { false }
        val shown = import(withSystem = false).items(received)
        settings.saveKeys(late)
        val updated = import(withSystem = false).apply(received, all, shown) as ImportResult.Updated
        assertEquals(true, updated.earlierCancelled)
        assertEquals(listOf(ExportedSection.Keybindings), updated.changed)
    }

    @Test
    fun theScreenIsMadeAgainWheneverTheAppChangedItsLanguage() {
        // All in effect but for the note.
        disk.fails = { it == 2 }
        assertEquals(ImportResult.Unfinished(false, remake = true), import(withSystem = false).apply(received, all))
        assertEquals(ImportEnd(ImportEnd.How.Completed, remake = false), import(withSystem = false).finish())
        // An app that ended before it set the language.
        clear()
        store.value = "en"
        disk.fails = { false }
        settle()
        endAfterWriting()
        assertEquals(ImportEnd(ImportEnd.How.Completed, remake = true), import(withSystem = false).finish())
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
        assertEquals(UNFINISHED.copy(remake = !withSystem), import(withSystem).apply(received, all))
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
        assertEquals(UNFINISHED, import(withSystem = false).apply(received, all))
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
        assertNull(SettingsImport.finishPending(context))
        prefs.edit(commit = true) { putString(SettingsKey.ImportPending.id, "not json") }
        assertTrue(AppSettings.importPending(context))
        assertEquals(ImportEnd(ImportEnd.How.None, remake = false), SettingsImport.finishPending(context))
        assertEquals(false, AppSettings.importPending(context))
    }

    private companion object {
        val NOT_APPLIED = ImportResult.NotApplied(earlierCancelled = false, remake = false)
        val UNFINISHED = ImportResult.Unfinished(earlierCancelled = false, remake = false)
    }
}
