package dev.tasty.android.settings.transfer

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.IconRef
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.Keybindings
import dev.tasty.android.settings.LanguageSetting
import dev.tasty.android.settings.Layout
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.PadAxis
import dev.tasty.android.settings.PadPlace
import dev.tasty.android.settings.QuickEntry
import dev.tasty.android.settings.SettingsKey
import dev.tasty.android.settings.StoredSettings
import kotlinx.coroutines.CoroutineScope
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_account.limits
import java.io.IOException

/** What the pages of settings files show while something goes on and after it, whatever page is open then. */
@RunWith(AndroidJUnit4::class)
class SettingsTransferTest {
    private val stored = StoredSettings("settings_transfer_test")
    private val disk = Disk(stored.prefs)
    private val store = Store("en")
    private val files = FakeFiles()
    private val steps = Steps()
    private val all = ExportedSection.entries.toSet()
    private val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 24 24\"><path d=\"M0 0h24v24z\"/></svg>"
    private val f5 = Keybindings.DEFAULT.with(AppAction.NewTab, listOf(KeyChord(key = "f5")))
    private val f6 = Keybindings.DEFAULT.with(AppAction.NewTab, listOf(KeyChord(key = "f6")))

    private lateinit var settings: AppSettings
    private lateinit var imports: SettingsImport
    private lateinit var transfer: SettingsTransfer

    private val state get() = transfer.state.value

    @Before
    fun settle() {
        stored.clear()
        settings = AppSettings(disk, stored.icons)
        settings.updateLayouts { Layouts(listOf(Layout("1", "desk", LayoutSetup.of()))) }
        // Before Android 13 the app keeps its language itself, and its disk can refuse it.
        imports = SettingsImport(settings, LanguageSetting(store, null))
        transfer = SettingsTransfer(settings, imports, files, { SAVED }, CoroutineScope(steps))
        files.contents["new.toml"] = document(imports.values().copy(keys = f5))
    }

    @After
    fun clear() = stored.clear()

    private fun document(
        values: SettingsValues,
        chosen: Set<ExportedSection> = all,
    ) = SettingsDocuments.write(SAVED, values, chosen, settings::iconBytes).bytes

    private fun pick(name: String) {
        transfer.askForImport()
        transfer.read(files.uri(name))
    }

    private fun open(name: String = "new.toml"): HeldImport {
        pick(name)
        steps.run()
        return checkNotNull(state.held) { "not read: ${state.imports}" }
    }

    private fun applied(name: String = "new.toml") {
        open(name)
        transfer.apply()
        steps.run()
    }

    private fun save(name: String) {
        transfer.openExport(all)
        transfer.makeDocument()
        steps.run()
        assertTrue(transfer.ask(document()))
        transfer.save(files.uri(name), all)
    }

    private fun document() = checkNotNull(state.export?.made)

    private fun sections(name: String) = open(name).items.map { it.section }.toSet()

    private fun imported() = state.imports.map { it.outcome }

    private fun exported() = state.exports.map { it.outcome }

    private fun lookAtAll() = (state.exports + state.imports).forEach { transfer.seen(it.id) }

    /** An import of the language too, which cannot be put back either: its note stays on the disk. */
    private fun leaveTheWayBack() {
        files.contents["ko.toml"] = desktopDocument("language", "[language]\ncode = \"ko\"").toByteArray()
        store.refuses = { it == "ko" }
        disk.commits = 0
        disk.fails = { it >= 2 }
        applied("ko.toml")
        assertEquals(UnfinishedImport("ko.toml"), state.unfinished)
        assertNull(state.held)
        disk.fails = { false }
    }

    // How an import ends

    @Test
    fun anImportEndsWithASuccessAndItsPageCloses() {
        applied()
        assertNull(state.held)
        assertEquals(listOf(TransferOutcome.Imported(false)), imported())
        assertEquals(f5, settings.keys.value)
        assertFalse(state.needsLook)
    }

    @Test
    fun anImportThatCannotBeAppliedStaysOnItsPage() {
        val held = open()
        disk.commits = 0
        disk.fails = { it == 1 }
        transfer.apply()
        steps.run()
        assertEquals(held.copy(note = ImportNote.Failed(false), answers = 1), state.held)
        assertEquals(emptyList<Any>(), imported())
        transfer.closeNote()
        assertEquals(held.copy(answers = 1), state.held)
    }

    @Test
    fun anImportWhosePageClosedMeanwhileTellsOfItselfByItsFile() {
        open()
        disk.commits = 0
        disk.fails = { it == 1 }
        transfer.apply()
        transfer.closeImport()
        steps.run()
        assertEquals(listOf(TransferOutcome.ImportFailed("new.toml", ImportFailure.Cancelled, false)), imported())
        assertTrue(state.needsLook)
    }

    @Test
    fun anImportThatDidNotEndIsTriedAgainAndUndone() {
        leaveTheWayBack()
        assertTrue(state.needsLook)
        assertEquals(emptyList<Any>(), imported())
        disk.fails = { true }
        transfer.tryAgain()
        assertNotNull(state.unfinished?.trying)
        steps.run()
        assertEquals(UnfinishedImport("ko.toml"), state.unfinished)
        disk.fails = { false }
        transfer.tryAgain()
        steps.run()
        assertNull(state.unfinished)
        assertEquals(listOf(TransferOutcome.ImportFailed("ko.toml", ImportFailure.Cancelled, false)), imported())
    }

    @Test
    fun anImportThatDidNotEndIsTriedAgainAndCompleted() {
        disk.commits = 0
        disk.fails = { it >= 2 }
        applied()
        assertEquals(UnfinishedImport("new.toml"), state.unfinished)
        disk.fails = { false }
        transfer.tryAgain()
        steps.run()
        assertNull(state.unfinished)
        assertEquals(listOf(TransferOutcome.Imported(false)), imported())
        assertEquals(f5, settings.keys.value)
    }

    @Test
    fun theNextImportDoesNotBeginBeforeTheOneBeforeItEnded() {
        leaveTheWayBack()
        open()
        disk.fails = { true }
        transfer.apply()
        steps.run()
        assertEquals(ImportNote.EarlierPending, state.held?.note)
        assertEquals(UnfinishedImport("ko.toml"), state.unfinished)
        assertEquals(Keybindings.DEFAULT, settings.keys.value)
        disk.fails = { false }
        transfer.apply()
        steps.run()
        assertNull(state.held)
        assertNull(state.unfinished)
        assertEquals(listOf(TransferOutcome.Imported(earlierCancelled = true)), imported())
        assertEquals(f5, settings.keys.value)
    }

    @Test
    fun anImportThatDidNotBeginSaysSoWhenItsPageClosedMeanwhile() {
        leaveTheWayBack()
        open()
        disk.fails = { true }
        transfer.apply()
        transfer.closeImport()
        steps.run()
        assertEquals(UnfinishedImport("ko.toml"), state.unfinished)
        assertEquals(listOf(TransferOutcome.ImportFailed("new.toml", ImportFailure.NotStarted, false)), imported())
        assertTrue(state.needsLook)
    }

    @Test
    fun aNextImportThatDoesNotEndEitherSaysThatTheEarlierOneWasCancelled() {
        leaveTheWayBack()
        store.refuses = { false }
        open()
        disk.commits = 0
        disk.fails = { it >= 3 }
        transfer.apply()
        steps.run()
        assertEquals(UnfinishedImport("new.toml"), state.unfinished)
        assertEquals(listOf(TransferOutcome.EarlierCancelled), imported())
    }

    /** The next import begins at the moment the lock is free, before what came of the try is taken in. */
    @Test
    fun aTryThatEndsDoesNotHideAnImportThatDidNotEndAfterIt() {
        leaveTheWayBack()
        open()
        transfer.tryAgain()
        transfer.apply()
        store.reading = {
            if (settings.text(SettingsKey.ImportPending) == null) {
                store.reading = {}
                disk.commits = 0
                disk.fails = { it >= 2 }
                steps.run()
            }
        }
        steps.run()
        assertNotNull(settings.text(SettingsKey.ImportPending))
        assertEquals(UnfinishedImport("new.toml"), state.unfinished)
        assertEquals(listOf(TransferOutcome.ImportFailed("ko.toml", ImportFailure.Cancelled, false)), imported())
        disk.fails = { false }
        transfer.tryAgain()
        steps.run()
        assertNull(settings.text(SettingsKey.ImportPending))
        assertNull(state.unfinished)
    }

    @Test
    fun whatTheStartOfTheAppEndedWaitsWithoutTheNameOfItsFile() {
        transfer.ended(ImportEnd(ImportEnd.How.Undone, remake = false), name = null)
        assertEquals(listOf(TransferOutcome.ImportFailed(null, ImportFailure.Cancelled, false)), imported())
        assertTrue(state.needsLook)
        transfer.ended(ImportEnd(ImportEnd.How.Pending, remake = false), name = null)
        assertEquals(UnfinishedImport(null), state.unfinished)
        transfer.ended(ImportEnd(ImportEnd.How.None, remake = false), name = null)
        assertNull(state.unfinished)
        assertEquals(1, state.imports.size)
        settle()
        transfer.ended(ImportEnd(ImportEnd.How.Completed, remake = false), name = null)
        assertEquals(listOf(TransferOutcome.Imported(false)), imported())
        assertFalse(state.needsLook)
    }

    @Test
    fun theScreenIsMadeAgainWhenTheAppTookAnotherLanguage() {
        applied()
        assertEquals(0, transfer.remakes.value)
        files.contents["ko.toml"] = desktopDocument("language", "[language]\ncode = \"ko\"").toByteArray()
        applied("ko.toml")
        assertEquals("ko", store.value)
        assertEquals(1, transfer.remakes.value)
    }

    // Files that cannot be read

    @Test
    fun aFileThatCannotBeReadSaysWhy() {
        val most = limits().documentBytes.toInt()
        files.contents["large"] = ByteArray(most + 1) { '#'.code.toByte() }
        files.contents["bytes"] = byteArrayOf(0xFF.toByte())
        files.contents["syntax"] = "[tasty_export\n".toByteArray()
        files.contents["old"] = "{\"format\":\"tasty-settings\",\"version\":1}".toByteArray()
        files.contents["other"] = "a = 1\n".toByteArray()
        files.contents["newer"] = desktopDocument("language", "[language]", version = 2).toByteArray()
        val sound = desktopDocument("language", "[language]")
        files.contents["header"] = sound.replace("version = 1", "version = \"one\"").toByteArray()
        files.contents["table"] = sound.replace("[language]", "").plus("\n").toByteArray()
        files.refuses["locked"] = SecurityException("no")
        files.refuses["broken"] = IOException("no")
        val problems =
            mapOf(
                "large" to ReadProblem.TooLarge,
                "bytes" to ReadProblem.NotSettings,
                "syntax" to ReadProblem.NotSettings,
                "old" to ReadProblem.NotSettings,
                "other" to ReadProblem.NotSettings,
                "newer" to ReadProblem.Newer,
                "header" to ReadProblem.Damaged,
                "table" to ReadProblem.Damaged,
                "locked" to ReadProblem.Unreadable,
                "broken" to ReadProblem.Unreadable,
                "missing" to ReadProblem.Unreadable,
            )
        for ((name, problem) in problems) {
            pick(name)
            steps.run()
            assertEquals(TransferOutcome.NotRead(name, problem), imported().first())
            assertNull(state.reading)
            assertNull(state.held)
        }
        val new = files.contents.getValue("new.toml")
        files.contents["most"] = new + ByteArray(most - new.size) { '#'.code.toByte() }
        open("most")
    }

    @Test
    fun theLastFileThatWasPickedCounts() {
        files.contents["other.toml"] = document(imports.values().copy(keys = f6))
        pick("new.toml")
        pick("other.toml")
        steps.run()
        assertEquals("other.toml", state.held?.name)
        assertEquals(emptyList<Any>(), imported())
    }

    /** The first file is read to its end while the system asks for the second. */
    private fun askAgainWhileTheFirstIsRead() {
        files.contents["other.toml"] = document(imports.values().copy(keys = f6))
        pick("new.toml")
        assertTrue(transfer.askForImport())
        steps.run()
        assertTrue(state.picking)
    }

    @Test
    fun aFilePickedAfterwardsCountsThoughTheFirstWasRead() {
        askAgainWhileTheFirstIsRead()
        transfer.read(files.uri("other.toml"))
        assertNull(state.held)
        assertFalse(state.picking)
        steps.run()
        assertEquals("other.toml", state.held?.name)
    }

    @Test
    fun theFirstFileCountsWhenNoOtherWasPicked() {
        askAgainWhileTheFirstIsRead()
        transfer.pickerClosed()
        assertFalse(state.picking)
        assertEquals("new.toml", state.held?.name)
        // It is about to open: no other file is asked for.
        assertFalse(transfer.askForImport())
        assertFalse(state.picking)
    }

    @Test
    fun theFirstFileDoesNotOpenWhenTheSecondCannotBeRead() {
        askAgainWhileTheFirstIsRead()
        transfer.read(files.uri("missing"))
        steps.run()
        assertNull(state.held)
        assertEquals(listOf(TransferOutcome.NotRead("missing", ReadProblem.Unreadable)), imported())
    }

    @Test
    fun aFileIsDroppedWhileItIsRead() {
        files.opened = { transfer.cancelReading() }
        pick("new.toml")
        assertNotNull(state.reading)
        steps.run()
        assertEquals(TransferState(), state)
        // One that could not have been read says nothing either.
        pick("missing")
        steps.run()
        assertEquals(TransferState(), state)
    }

    // Exports

    @Test
    fun whatWasExportedChangesNothingWhenItIsImported() {
        val icon = settings.addIcon(svg.toByteArray(), colored = true).file
        settings.updateEasy { it.copy(buttons = listOf(QuickEntry.Run(AppAction.NewTab, icon = IconRef.User(icon)))) }
        settings.saveKeys(f5)
        save("out.toml")
        steps.run()
        assertEquals(listOf(TransferOutcome.Exported("out.toml", LeftOut.NONE)), exported())
        val held = open("out.toml")
        assertEquals(all, held.items.map { it.section }.toSet())
        assertFalse(held.items.toString(), held.changes)
        transfer.apply()
        steps.run()
        assertNull(state.held?.applying)
        settings.saveKeys(f6)
        assertTrue(open("out.toml").changes)
    }

    @Test
    fun theFileHasTheBytesOfTheDocument() {
        val icon = settings.addIcon(svg.toByteArray(), colored = true).file
        settings.updateEasy { it.copy(buttons = listOf(QuickEntry.Run(AppAction.NewTab, icon = IconRef.User(icon)))) }
        settings.saveKeys(f5)
        val expected = SettingsDocuments.write(SAVED, imports.values(), all, settings::iconBytes).bytes
        save("out")
        steps.run()
        assertArrayEquals(expected, files.contents["out"])
    }

    @Test
    fun aDocumentIsMadeAgainWhenSomethingElseIsPickedMeanwhile() {
        transfer.openExport(all)
        transfer.makeDocument()
        transfer.toggleExport(ExportedSection.Language)
        assertNotNull(state.export?.making)
        steps.run()
        // It is there, but the user was not asked yet.
        val before = document()
        transfer.toggleExport(ExportedSection.KeyRemote)
        assertFalse(transfer.ask(before))
        steps.run()
        assertTrue(transfer.ask(document()))
        transfer.save(files.uri("out.toml"), all)
        steps.run()
        assertEquals(all - ExportedSection.Language - ExportedSection.KeyRemote, sections("out.toml"))
    }

    @Test
    fun aDocumentIsNotSavedAfterSomethingElseWasPicked() {
        transfer.openExport(all)
        transfer.makeDocument()
        steps.run()
        assertTrue(transfer.ask(document()))
        transfer.toggleExport(ExportedSection.Language)
        steps.run()
        // The user is asked already, and only once.
        assertEquals(ExportForm(all - ExportedSection.Language), state.export)
        transfer.save(files.uri("out.toml"), all)
        steps.run()
        assertEquals(all - ExportedSection.Language, sections("out.toml"))
    }

    @Test
    fun withNothingPickedAnyMoreNoFileIsAskedFor() {
        transfer.openExport(setOf(ExportedSection.Language))
        transfer.makeDocument()
        transfer.toggleExport(ExportedSection.Language)
        steps.run()
        assertEquals(ExportForm(emptySet()), state.export)
        transfer.toggleExport(ExportedSection.Language)
        steps.run()
        assertEquals(ExportForm(setOf(ExportedSection.Language)), state.export)
    }

    @Test
    fun aFileIsWrittenToItsEndWhenThePageIsLeft() {
        save("out.toml")
        assertEquals(1, state.saving.size)
        transfer.closeExport()
        assertNull(files.contents["out.toml"])
        steps.run()
        assertNotNull(files.contents["out.toml"])
        assertEquals(emptyList<Any>(), state.saving)
        assertEquals(1, state.exports.size)
    }

    @Test
    fun aFileThatCannotBeWrittenSaysWhatTheSystemSaid() {
        files.refuses["out.toml"] = IOException("no space left")
        save("out.toml")
        steps.run()
        assertEquals(listOf(TransferOutcome.ExportFailed("out.toml", "no space left")), exported())
        assertTrue(state.needsLook)
    }

    @Test
    fun anExportWhoseProcessEndedMeanwhileHasOnlyWhatWasPicked() {
        transfer.save(files.uri("out.toml"), setOf(ExportedSection.Keybindings))
        steps.run()
        assertEquals(listOf(ExportedSection.Keybindings), open("out.toml").items.map { it.section })
    }

    private fun tooDeep(): EasyControls {
        var deep: QuickEntry = QuickEntry.Run(AppAction.NewTab)
        repeat(EasyControls.MAX_LEVEL + 1) { deep = QuickEntry.Menu(1, listOf(deep)) }
        return EasyControls(listOf(deep))
    }

    @Test
    fun anExportSaysWhatIsNotInItAsItIsHere() {
        settings.updateEasy { tooDeep() }
        save("parts")
        steps.run()
        val parts = LeftOut(listOf(ExportedSection.EasyControls), 0, emptyList())
        assertEquals(TransferOutcome.Exported("parts", parts), exported().first())
        assertTrue(state.needsLook)

        val large = svg.replace("><path", "><!--${"x".repeat(limits().svgBytes.toInt())}--><path").toByteArray()
        val icon = settings.addIcon(large, colored = false).file
        settings.updateEasy { it.copy(buttons = listOf(QuickEntry.Run(AppAction.NewTab, icon = IconRef.User(icon)))) }
        save("icons")
        steps.run()
        assertEquals(TransferOutcome.Exported("icons", LeftOut(emptyList(), 1, emptyList())), exported().first())

        settings.updateEasy { EasyControls.FIRST }
        lookAtAll()
        val place = PadPlace(PadAxis.Free(1.5f), PadAxis.Start)
        settings.updateLayouts { Layouts(listOf(Layout("1", "desk", LayoutSetup.of(place = place)))) }
        save("changed")
        steps.run()
        val changed = LeftOut(emptyList(), 0, listOf(ExportedSection.Layouts))
        assertEquals(TransferOutcome.Exported("changed", changed), exported().first())
        assertFalse(state.needsLook)
    }

    @Test
    fun withNothingLeftToSaveNoFileIsAskedFor() {
        settings.updateEasy { tooDeep() }
        transfer.openExport(setOf(ExportedSection.EasyControls))
        transfer.makeDocument()
        steps.run()
        assertEquals(ExportForm(setOf(ExportedSection.EasyControls), problem = ExportProblem.NothingLeft), state.export)
        assertFalse(state.needsLook)
    }

    @Test
    fun aDocumentOverTheLimitSaysHowLargeEachPartIs() {
        val most = limits().svgBytes.toInt()
        val large = svg.replace("><path", "><!--${"x".repeat(most - svg.length - 7)}--><path").toByteArray()
        val icons = List(17) { settings.addIcon(large, colored = false).file }
        val runs = icons.map { QuickEntry.Run(AppAction.NewTab, icon = IconRef.User(it)) }
        settings.updateEasy { it.copy(buttons = listOf(QuickEntry.Menu(1, runs))) }
        transfer.openExport(all)
        transfer.makeDocument()
        steps.run()
        val form = checkNotNull(state.export)
        assertFalse(form.asks)
        val size = (form.problem as ExportProblem.TooLarge).size
        assertTrue("$size", size > limits().documentBytes.toLong())
        assertEquals(all, form.sizes.keys)
        assertTrue(form.sizes.getValue(ExportedSection.EasyControls) > limits().documentBytes.toLong())
        transfer.toggleExport(ExportedSection.EasyControls)
        transfer.makeDocument()
        steps.run()
        assertTrue(checkNotNull(state.export).asks)
    }

    @Test
    fun anExportThatCannotTellAboutTheDeviceIsNotMade() {
        transfer = SettingsTransfer(settings, imports, files, { error("no name") }, CoroutineScope(steps))
        transfer.openExport(all)
        transfer.makeDocument()
        steps.run()
        val form = checkNotNull(state.export)
        assertNull(form.making)
        assertNull(form.made)
        assertEquals(ExportProblem.NotMade("no name"), form.problem)
        transfer.save(files.uri("out.toml"), all)
        assertEquals(1, state.saving.size)
        steps.run()
        assertEquals(emptyList<Any>(), state.saving)
        assertEquals(TransferOutcome.ExportFailed("out.toml", "no name"), exported().first())
        assertNull(files.contents["out.toml"])
    }

    // Results that wait

    @Test
    fun eachWayKeepsItsOwnResults() {
        files.refuses["out.toml"] = IOException("no")
        save("out.toml")
        steps.run()
        applied()
        assertEquals(1, state.exports.size)
        assertEquals(1, state.imports.size)
        lookAtAll()
        pick("missing")
        assertEquals(1, state.exports.size)
        assertEquals(0, state.imports.size)
        steps.run()
    }

    @Test
    fun onlyWhatWasSeenGoesWhenSomethingNewBegins() {
        files.refuses["one"] = IOException("no")
        files.refuses["two"] = IOException("no")
        save("one")
        steps.run()
        // It ends while the user is asked for the next file, so it is not seen when that one begins.
        transfer.openExport(all)
        transfer.makeDocument()
        steps.run()
        lookAtAll()
        transfer.save(files.uri("two"), all)
        steps.run()
        assertEquals(
            listOf(TransferOutcome.ExportFailed("two", "no"), TransferOutcome.ExportFailed("one", "no")),
            exported(),
        )
        // Asked for and given up: nothing goes.
        lookAtAll()
        transfer.openExport(all)
        transfer.makeDocument()
        steps.run()
        transfer.closeExport()
        assertEquals(2, state.exports.size)
        save("three")
        steps.run()
        assertEquals(listOf(TransferOutcome.Exported("three", LeftOut.NONE)), exported())
    }

    @Test
    fun aNewResultTakesThePlaceOfASuccessOnly() {
        save("one")
        steps.run()
        files.refuses["two"] = IOException("no")
        save("two")
        steps.run()
        assertEquals(listOf(TransferOutcome.ExportFailed("two", "no")), exported())
        save("three")
        steps.run()
        val both = listOf(TransferOutcome.Exported("three", LeftOut.NONE), TransferOutcome.ExportFailed("two", "no"))
        assertEquals(both, exported())
        transfer.close(state.exports.first().id)
        assertEquals(both.drop(1), exported())
    }

    @Test
    fun aCancelledImportNobodySawIsStillToldAfterTheNextOne() {
        leaveTheWayBack()
        applied()
        assertEquals(listOf(TransferOutcome.Imported(earlierCancelled = true)), imported())
        files.contents["other.toml"] = document(imports.values().copy(keys = f6))
        applied("other.toml")
        assertEquals(listOf(TransferOutcome.Imported(false), TransferOutcome.EarlierCancelled), imported())
    }

    @Test
    fun aWarningWaitsUntilItIsSeen() {
        pick("missing")
        steps.run()
        assertTrue(state.needsLook)
        transfer.seen(state.imports.single().id)
        assertFalse(state.needsLook)
        assertEquals(1, state.imports.size)
    }

    // Settings that change under the list

    @Test
    fun aListThatIsNoLongerTrueIsMadeAgain() {
        val held = open()
        transfer.toggleImport(ExportedSection.Language)
        settings.saveKeys(f6)
        transfer.apply()
        steps.run()
        val now = checkNotNull(state.held)
        assertEquals(ImportNote.Updated(listOf(ExportedSection.Keybindings), false), now.note)
        assertEquals(held.chosen - ExportedSection.Language, now.chosen)
        assertTrue(now.items != held.items)
        assertEquals(f6, settings.keys.value)
        transfer.apply()
        assertNull(state.held?.note)
        steps.run()
        assertEquals(f5, settings.keys.value)
    }

    @Test
    fun aListThatChangesNothingAnyMoreSaysOnlyThat() {
        open()
        settings.saveKeys(f5)
        transfer.apply()
        steps.run()
        assertFalse(checkNotNull(state.held).changes)
        assertNull(state.held?.note)
        // No band says so, but the page has an answer to show at its top.
        assertEquals(1, state.held?.answers)
        // The same, with an import from before that was cancelled on the way.
        settings.saveKeys(Keybindings.DEFAULT)
        leaveTheWayBack()
        open()
        settings.saveKeys(f5)
        transfer.apply()
        steps.run()
        assertFalse(checkNotNull(state.held).changes)
        assertEquals(ImportNote.EarlierCancelled, state.held?.note)
        assertNull(state.unfinished)
    }

    @Test
    fun aListThatClosedBeforeItWasFoundUntrueIsToldOf() {
        leaveTheWayBack()
        open()
        settings.saveKeys(f6)
        transfer.apply()
        transfer.closeImport()
        steps.run()
        val changed = TransferOutcome.ImportFailed("new.toml", ImportFailure.SettingsChanged, earlierCancelled = true)
        assertEquals(listOf(changed), imported())
        assertEquals(f6, settings.keys.value)
    }

    @Test
    fun aChangeInAPartThatIsNotPickedDoesNotMatter() {
        open()
        transfer.toggleImport(ExportedSection.Keybindings)
        settings.saveKeys(f6)
        transfer.apply()
        steps.run()
        assertEquals(listOf(TransferOutcome.Imported(false)), imported())
        assertEquals(f6, settings.keys.value)
    }

    @Test
    fun editsThatAreNotSavedGoWithTheKeysThatWereImported() {
        settings.keyDraft.value = f6
        assertTrue(open().items.single { it.section == ExportedSection.Keybindings }.draft)
        transfer.apply()
        steps.run()
        assertNull(settings.keyDraft.value)
    }

    @Test
    fun nothingIsPickedWhileItIsApplied() {
        val held = open()
        transfer.apply()
        val work = state.held?.applying
        transfer.toggleImport(ExportedSection.Keybindings)
        transfer.apply()
        assertEquals(held.copy(applying = work), state.held)
        steps.run()
        assertEquals(1, state.imports.size)
    }

    @Test
    fun thePartsThatCannotBeReadSayWhy() {
        val icon = svg.replace("><path", "><!--${"x".repeat(limits().svgBytes.toInt())}--><path")
        val easy =
            "[easy_controls]\nbuttons = []\n[[easy_controls.icons]]\n" +
                "id = \"a\"\ncolored = false\nsvg = '''$icon'''"
        files.contents["parts"] =
            (
                desktopDocument("clouds", "[clouds]") +
                    desktopSection("language", "[language]\ncode = \"ko\"", schema = 9) +
                    desktopSection("keybindings", "[keybindings]\nactions = 1") +
                    desktopSection("general", "[general]") +
                    desktopSection("easy_controls", easy)
            ).toByteArray()
        val held = open("parts")
        assertEquals(emptyList<Any>(), held.items)
        val reasons = held.unread.associate { it.name to it.reason }
        assertEquals(UnreadReason.Unknown, reasons["clouds"])
        assertEquals(UnreadReason.Newer, reasons["language"])
        assertEquals(UnreadReason.Invalid, reasons["keybindings"])
        assertEquals(UnreadReason.IconTooLarge, reasons["easy_controls"])
        assertEquals(listOf("general"), held.unused.map { it.name })
    }
}
