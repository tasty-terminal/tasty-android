package dev.tasty.android.ui.settings

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.Keybindings
import dev.tasty.android.settings.LanguageSetting
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.firstControls
import dev.tasty.android.settings.transfer.ExportForm
import dev.tasty.android.settings.transfer.ExportProblem
import dev.tasty.android.settings.transfer.FakeFiles
import dev.tasty.android.settings.transfer.ImportEnd
import dev.tasty.android.settings.transfer.ImportFailure
import dev.tasty.android.settings.transfer.SAVED
import dev.tasty.android.settings.transfer.SettingsDocuments
import dev.tasty.android.settings.transfer.SettingsImport
import dev.tasty.android.settings.transfer.SettingsTransfer
import dev.tasty.android.settings.transfer.Steps
import dev.tasty.android.settings.transfer.Store
import dev.tasty.android.settings.transfer.TransferOutcome
import dev.tasty.android.settings.transfer.TransferResult
import dev.tasty.android.settings.transfer.TransferState
import dev.tasty.android.settings.transfer.desktopDocument
import dev.tasty.android.settings.transfer.desktopSection
import dev.tasty.android.ui.LocalBesideAnotherApp
import dev.tasty.android.ui.SettingsScreen
import dev.tasty.android.ui.TastyTokens
import dev.tasty.android.ui.theme.TastyTheme
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.CoroutineScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_account.limits
import java.io.IOException

/** The pages of Import and export: what they do with a tap, and what stays when they close or are made again. */
@RunWith(AndroidJUnit4::class)
class TransferPagesTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val settings = AppSettings.of(context)
    private val store = Store("en")
    private val imports = SettingsImport(settings, LanguageSetting(store, null))
    private val files = FakeFiles()
    private val steps = Steps()
    private var transfer = begin(TransferState())
    private val f5 = Keybindings.DEFAULT.with(AppAction.NewTab, listOf(KeyChord(key = "f5")))
    private val state get() = transfer.state.value
    private var open by mutableStateOf(true)

    // As the window is itself while there is none of its own here.
    private var window by mutableStateOf<WindowInfo?>(null)
    private var beside by mutableStateOf(false)

    private fun begin(first: TransferState) =
        SettingsTransfer(settings, imports, files, { SAVED }, CoroutineScope(steps), first)

    /** The system's pickers, which wait for the test to [answer]. */
    private class Pickers : ActivityResultRegistry() {
        var asked: Any? = null
        var times = 0
        private var code = 0

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            code = requestCode
            asked = input
            times++
        }

        fun answer(uri: Uri?) {
            asked = null
            dispatchResult(code, uri)
        }
    }

    private val pickers = Pickers()

    @Before
    fun settle() {
        putBack()
        files.contents["new.toml"] =
            SettingsDocuments
                .write(SAVED, imports.values().copy(keys = f5), ExportedSection.entries.toSet(), settings::iconBytes)
                .bytes
    }

    @After
    fun putBack() {
        settings.firstControls()
        settings.saveKeys(Keybindings.DEFAULT)
        settings.updateLayouts { Layouts() }
        settings.keyDraft.value = null
    }

    private fun text(
        id: Int,
        vararg args: Any,
    ) = context.getString(id, *args)

    private fun show() =
        rule.runOnUiThread {
            rule.activity.setContent {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides
                        object : ActivityResultRegistryOwner {
                            override val activityResultRegistry = pickers
                        },
                    LocalWindowInfo provides (window ?: LocalWindowInfo.current),
                    LocalBesideAnotherApp provides beside,
                ) {
                    TastyTheme(darkTheme = true) {
                        if (open) {
                            val below = Modifier.windowInsetsPadding(WindowInsets.statusBars)
                            SettingsScreen(onClose = { open = false }, modifier = below, transfer = transfer)
                        }
                    }
                }
            }
        }

    private fun tap(
        id: Int,
        vararg args: Any,
    ) {
        val name = text(id, *args)
        if (rule.onAllNodesWithText(name).fetchSemanticsNodes().isEmpty()) {
            rule.onNode(hasScrollAction()).performScrollToNode(hasText(name))
        }
        rule.onNodeWithText(name).performClick()
        rule.waitForIdle()
    }

    private fun back() {
        rule.onNodeWithContentDescription(text(R.string.page_back)).performClick()
        rule.waitForIdle()
    }

    private fun systemBack() {
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    private fun work() {
        steps.run()
        rule.waitForIdle()
    }

    private fun answer(name: String?) {
        rule.runOnUiThread { pickers.answer(name?.let(files::uri)) }
        rule.waitForIdle()
    }

    private fun there(
        id: Int,
        vararg args: Any,
    ) = rule.onAllNodesWithText(text(id, *args)).fetchSemanticsNodes().isNotEmpty()

    /** Whether the preview is open. Its title is also the row that opens it, so its button tells. */
    private fun previewed() = there(R.string.btn_apply)

    private fun openPage() {
        show()
        tap(R.string.settings_transfer)
    }

    private fun openImport() {
        openPage()
        tap(R.string.transfer_import)
        answer("new.toml")
        work()
        assertTrue(previewed())
    }

    @Test
    fun whatIsPickedGoesToTheFileTheUserNamed() {
        openPage()
        tap(R.string.transfer_export)
        for (name in listOf(R.string.settings_language, R.string.size_title, R.string.settings_keys)) tap(name)
        tap(R.string.a11y_easy)
        tap(R.string.pad_name)
        rule.onNodeWithText(text(R.string.transfer_save_file)).assertIsNotEnabled()
        tap(R.string.settings_keys)
        rule.onNodeWithText(text(R.string.transfer_save_file)).assertIsEnabled()
        tap(R.string.transfer_save_file)
        assertNull(pickers.asked)
        work()
        assertEquals("tasty-settings.toml", pickers.asked)
        // Given up: the page is as it was.
        answer(null)
        rule.onNodeWithText(text(R.string.a11y_easy)).assertIsOff()
        tap(R.string.transfer_save_file)
        work()
        answer("mine.toml")
        assertTrue(there(R.string.transfer_import))
        work()
        assertTrue(there(R.string.transfer_exported, "mine.toml"))
        val written = SettingsDocuments.read(files.contents.getValue("mine.toml").inputStream())
        assertEquals(listOf("keybindings"), written.sections.map { it.name })
        // The next export starts with everything.
        tap(R.string.transfer_export)
        assertEquals(ExportedSection.entries.toSet(), state.export?.chosen)
        back()
        assertNull(state.export)
    }

    @Test
    fun whatIsSavedIsWhatThePageShowedWhenItAskedForTheFile() {
        openPage()
        tap(R.string.transfer_export)
        tap(R.string.transfer_save_file)
        tap(R.string.settings_language)
        assertEquals(0, pickers.times)
        // The first is made, and before the page can ask for its file something else is picked.
        rule.runOnUiThread {
            steps.run()
            transfer.toggleExport(ExportedSection.KeyRemote)
            steps.run()
        }
        rule.waitForIdle()
        assertEquals(1, pickers.times)
        rule.onNodeWithText(text(R.string.settings_language)).assertIsOff()
        rule.onNodeWithText(text(R.string.pad_name)).assertIsOff()
        answer("mine.toml")
        work()
        val written = SettingsDocuments.read(files.contents.getValue("mine.toml").inputStream())
        assertEquals(setOf("layouts", "keybindings", "easy_controls"), written.sections.map { it.name }.toSet())
    }

    /** The file is read to its end while the system asks for another. */
    private fun askAgain() {
        openPage()
        tap(R.string.transfer_import)
        answer("new.toml")
        tap(R.string.transfer_import)
        work()
        assertFalse(previewed())
    }

    @Test
    fun theFileThatWasPickedLastIsTheOneThatOpens() {
        askAgain()
        files.contents["other.toml"] = files.contents.getValue("new.toml")
        answer("other.toml")
        assertFalse(previewed())
        work()
        assertTrue(previewed())
        assertEquals("other.toml", state.held?.name)
    }

    @Test
    fun aFileFromBeforeDoesNotOpenWhenTheLastOneCannotBeRead() {
        askAgain()
        answer("missing")
        work()
        assertFalse(previewed())
        assertEquals(1, state.imports.size)
    }

    @Test
    fun aFileFromBeforeOpensWhenNoOtherWasPicked() {
        askAgain()
        answer(null)
        assertTrue(previewed())
        assertEquals("new.toml", state.held?.name)
    }

    @Test
    fun anActivityThatIsMadeAgainWithoutAnAnswerDoesNotWaitForOne() {
        askAgain()
        rule.activityRule.scenario.recreate()
        show()
        rule.waitForIdle()
        assertFalse(state.picking)
        assertTrue(previewed())
    }

    @Test
    fun aFileThatWasReadAsThePageClosedDoesNotOpenLater() {
        openPage()
        tap(R.string.transfer_import)
        answer("new.toml")
        rule.runOnUiThread {
            steps.run()
            assertNotNull(state.held)
            rule.activity.onBackPressedDispatcher.onBackPressed()
        }
        rule.waitForIdle()
        assertNull(state.held)
        tap(R.string.settings_transfer)
        assertTrue(there(R.string.transfer_import))
        assertFalse(previewed())
    }

    @Test
    fun anImportIsLookedThroughAndApplied() {
        openImport()
        rule
            .onNodeWithContentDescription(text(R.string.transfer_show, text(R.string.settings_keys)))
            .performClick()
        rule.waitForIdle()
        assertTrue(there(R.string.tab_new))
        back()
        assertNotNull(state.held)
        tap(R.string.btn_apply)
        work()
        assertEquals(f5, settings.keys.value)
        assertTrue(there(R.string.transfer_imported))
        assertTrue(there(R.string.transfer_export))
        rule.onNodeWithContentDescription(text(R.string.btn_dismiss)).performClick()
        rule.waitForIdle()
        assertFalse(there(R.string.transfer_imported))
    }

    @Test
    fun cancelLeavesThePageAndChangesNothing() {
        openImport()
        tap(R.string.btn_cancel)
        assertNull(state.held)
        assertTrue(there(R.string.transfer_import))
        assertEquals(Keybindings.DEFAULT, settings.keys.value)
        back()
        back()
        assertFalse(open)
    }

    @Test
    fun aPageIsNotLeftWhileItsImportIsApplied() {
        openImport()
        tap(R.string.btn_apply)
        systemBack()
        back()
        assertTrue(previewed())
        assertNotNull(state.held?.applying)
        assertTrue(open)
        work()
        assertTrue(there(R.string.transfer_imported))
        systemBack()
        assertTrue(there(R.string.settings_general))
    }

    @Test
    fun aReadingShowsOnlyOnceItTakesLongerAndGoesWithItsPage() {
        openPage()
        tap(R.string.transfer_import)
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { pickers.answer(files.uri("new.toml")) }
        rule.mainClock.advanceTimeByFrame()
        assertFalse(there(R.string.transfer_reading))
        rule.mainClock.advanceTimeBy(TastyTokens.MOTION_BUSY_DELAY_MILLIS + FRAMES_MS)
        assertTrue(there(R.string.transfer_reading))
        rule.mainClock.autoAdvance = true
        back()
        assertNull(state.reading)
        work()
        assertNull(state.held)
        tap(R.string.settings_transfer)
        assertFalse(there(R.string.transfer_reading))
        assertEquals(0, state.imports.size)
    }

    @Test
    fun anImportThatHasNotEndedCannotBeClosedAndIsTriedAgain() {
        transfer.ended(ImportEnd(ImportEnd.How.Pending, remake = false), name = null)
        show()
        assertTrue(there(R.string.transfer_check))
        tap(R.string.settings_transfer)
        assertTrue(there(R.string.transfer_unfinished_title))
        rule.onNodeWithContentDescription(text(R.string.btn_dismiss)).assertDoesNotExist()
        tap(R.string.btn_try_again)
        rule.onNodeWithText(text(R.string.btn_try_again)).assertIsNotEnabled()
        // Seen, but it is not over.
        back()
        assertTrue(there(R.string.transfer_check))
        work()
        assertFalse(there(R.string.transfer_check))
    }

    @Test
    fun theMarkGoesOnceTheResultWasInView() {
        pickMissing(1)
        show()
        assertTrue(there(R.string.transfer_check))
        assertFalse(state.imports.single().seen)
        tap(R.string.settings_transfer)
        assertTrue(state.imports.single().seen)
        back()
        assertFalse(there(R.string.transfer_check))
        // It waits until it is closed or something else begins.
        assertEquals(1, state.imports.size)
    }

    private fun pickMissing(times: Int) =
        repeat(times) {
            transfer.askForImport()
            transfer.read(files.uri("missing-$it"))
            steps.run()
        }

    @Test
    fun aResultBelowTheScreenIsNotSeenBeforeItIsScrolledTo() {
        pickMissing(MANY)
        openPage()
        assertTrue(state.imports.first().seen)
        assertFalse(state.imports.last().seen)
        rule.onNode(hasScrollAction()).performScrollToIndex(MANY - 1)
        rule.waitForIdle()
        assertTrue(state.imports.last().seen)
    }

    @Test
    fun aResultIsNotSeenWhileTheAppIsBehind() {
        openPage()
        rule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        pickMissing(1)
        rule.waitForIdle()
        assertFalse(state.imports.single().seen)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        rule.waitUntil(WAIT_MS) { state.imports.single().seen }
    }

    @Test
    fun aResultBesideAnotherAppIsSeenButNotOneUnderAWindowOfTheSystem() {
        window =
            object : WindowInfo {
                override val isWindowFocused = false
            }
        openPage()
        pickMissing(1)
        rule.waitForIdle()
        assertTrue(there(R.string.transfer_file_heading))
        assertFalse(state.imports.single().seen)
        rule.runOnUiThread { beside = true }
        rule.waitForIdle()
        assertTrue(state.imports.single().seen)
    }

    @Test
    fun allOfItStaysWhenTheActivityIsMadeAgain() {
        files.refuses["out.toml"] = IOException("no")
        transfer.save(files.uri("out.toml"), ExportedSection.entries.toSet())
        steps.run()
        openImport()
        tap(R.string.size_title)
        val chosen = state.held?.chosen
        rule.activityRule.scenario.recreate()
        show()
        rule.waitForIdle()
        assertTrue(previewed())
        assertEquals(chosen, state.held?.chosen)
        rule.onNodeWithText(text(R.string.size_title)).assertIsOff()
        tap(R.string.btn_apply)
        rule.activityRule.scenario.recreate()
        show()
        rule.waitForIdle()
        work()
        assertTrue(there(R.string.transfer_imported))
        assertEquals(1, state.exports.size)
    }

    @Test
    fun closingSettingsClosesTheImport() {
        openImport()
        rule.runOnUiThread { open = false }
        rule.waitForIdle()
        assertNull(state.held)
        rule.runOnUiThread { open = true }
        rule.waitForIdle()
        assertTrue(there(R.string.settings_general))
    }

    @Test
    fun aListThatWasMadeAgainSaysSoAtItsTop() {
        openImport()
        settings.saveKeys(Keybindings.DEFAULT.with(AppAction.NewTab, emptyList()))
        tap(R.string.btn_apply)
        work()
        assertTrue(there(R.string.transfer_updated_title))
        rule.onNodeWithContentDescription(text(R.string.btn_dismiss)).assertDoesNotExist()
        rule.onNodeWithText(text(R.string.btn_apply)).assertIsEnabled()
        tap(R.string.btn_apply)
        work()
        assertEquals(f5, settings.keys.value)
    }

    private fun shows(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun keysThatGoBackToTheirDefaultAreToldOfWhoeverSavedThem() {
        settings.saveKeys(Keybindings.DEFAULT.with(AppAction.RenameTab, listOf(KeyChord(key = "f3"))))
        val body = "[keybindings.actions]\nnew_tab = [\"f5\"]"
        val reset = context.resources.getQuantityString(R.plurals.transfer_reset_here, 1, 1)
        files.contents["new.toml"] = desktopDocument("keybindings", body, platform = "android").toByteArray()
        openImport()
        assertTrue(shows(reset))
        tap(R.string.btn_cancel)
        files.contents["new.toml"] = desktopDocument("keybindings", body, platform = "macos").toByteArray()
        tap(R.string.transfer_import)
        answer("new.toml")
        work()
        assertTrue(shows("${text(R.string.transfer_other_platform, "macOS")} $reset"))
        tap(R.string.btn_cancel)
        // Nothing would go back: nothing is said, not even who saved it.
        settings.saveKeys(Keybindings.DEFAULT)
        tap(R.string.transfer_import)
        answer("new.toml")
        work()
        assertTrue(previewed())
        assertFalse(shows(reset))
        assertFalse(there(R.string.transfer_other_platform, "macOS"))
    }

    @Test
    fun keysThatOtherActionsUseAreNotToldAsGoingBack() {
        settings.saveKeys(Keybindings.DEFAULT)
        val default = Keybindings.DEFAULT[AppAction.NewWorkspace].single().token
        val body = "[keybindings.actions]\nnew_tab = [\"$default\"]"
        files.contents["new.toml"] = desktopDocument("keybindings", body, platform = "android").toByteArray()
        openImport()
        assertTrue(shows(context.resources.getQuantityString(R.plurals.transfer_default_taken, 1, 1)))
        assertFalse(shows(context.resources.getQuantityString(R.plurals.transfer_reset_here, 1, 1)))
    }

    @Test
    fun anImportThatFailedSaysWhy() {
        val words =
            mapOf(
                ImportFailure.Cancelled to R.string.transfer_failed_body,
                ImportFailure.NotStarted to R.string.transfer_earlier_first,
                ImportFailure.SettingsChanged to R.string.transfer_changed,
            )
        val failures = ImportFailure.entries.map { TransferOutcome.ImportFailed("${it.name}.toml", it, false) }
        transfer = begin(TransferState(imports = failures.mapIndexed { i, failure -> TransferResult(i + 1L, failure) }))
        openPage()
        for (failure in ImportFailure.entries) {
            assertTrue(failure.name, there(words.getValue(failure)))
            assertTrue(failure.name, shows("${failure.name}.toml"))
        }
    }

    @Test
    fun aPartOverTheLimitDoesNotReadAsTheLimit() {
        val over = limits().documentBytes.toLong() + 1
        openPage()
        tap(R.string.transfer_export)
        rule.runOnUiThread {
            transfer.closeExport()
            transfer.openExport(
                ExportForm(
                    setOf(ExportedSection.EasyControls),
                    problem = ExportProblem.TooLarge(over),
                    sizes = mapOf(ExportedSection.EasyControls to over, ExportedSection.Language to over - 1),
                ),
            )
        }
        rule.waitForIdle()
        assertTrue(there(R.string.transfer_over_body, "4.1 MiB", "4 MiB"))
        // A row is one node with all of its words.
        val row = hasText(text(R.string.a11y_easy))
        rule.onNode(hasScrollAction()).performScrollToNode(row)
        rule.onNode(row).assertTextContains("4.1 MiB")
        rule.onNode(hasText(text(R.string.settings_language))).assertTextContains("4 MiB")
    }

    /** An import with more rows than the screen has room for. */
    private fun openLongImport() {
        val more = (1..MANY).joinToString("") { desktopSection("unknown_$it", "[unknown_$it]") }
        files.contents["new.toml"] =
            files.contents.getValue("new.toml") + (more + desktopSection("general", "[general]")).toByteArray()
        openImport()
    }

    @Test
    fun aListThatChangesNothingAnyMoreShowsItsTop() {
        openLongImport()
        rule.onNode(hasScrollAction()).performScrollToNode(hasText(text(R.string.transfer_unused)))
        assertFalse(there(R.string.transfer_can_heading))
        settings.saveKeys(f5)
        // Over before the page would show that something goes on.
        rule.runOnUiThread {
            transfer.apply()
            steps.run()
        }
        rule.waitForIdle()
        assertNull(state.held?.note)
        assertTrue(rule.onAllNodesWithText(text(R.string.transfer_same_title), true).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun aListStaysWhereItWasWhenAPageOverItCloses() {
        openLongImport()
        settings.saveKeys(Keybindings.DEFAULT.with(AppAction.NewTab, emptyList()))
        tap(R.string.btn_apply)
        work()
        assertTrue(there(R.string.transfer_updated_title))
        tap(R.string.transfer_unused)
        assertFalse(there(R.string.btn_apply))
        back()
        assertTrue(there(R.string.transfer_unused))
        assertFalse(there(R.string.transfer_updated_title))
    }

    private companion object {
        const val MANY = 60
        const val FRAMES_MS = 100L
        const val WAIT_MS = 5_000L
    }
}
