package dev.tasty.android.ui.settings

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.Keybindings
import dev.tasty.android.settings.LanguageSetting
import dev.tasty.android.settings.Layout
import dev.tasty.android.settings.LayoutBay
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.PadKey
import dev.tasty.android.settings.firstControls
import dev.tasty.android.settings.transfer.ExportForm
import dev.tasty.android.settings.transfer.ExportProblem
import dev.tasty.android.settings.transfer.FakeFiles
import dev.tasty.android.settings.transfer.HeldImport
import dev.tasty.android.settings.transfer.ImportFailure
import dev.tasty.android.settings.transfer.ImportNote
import dev.tasty.android.settings.transfer.LeftOut
import dev.tasty.android.settings.transfer.ReadProblem
import dev.tasty.android.settings.transfer.SAVED
import dev.tasty.android.settings.transfer.SettingsDocuments
import dev.tasty.android.settings.transfer.SettingsImport
import dev.tasty.android.settings.transfer.SettingsTransfer
import dev.tasty.android.settings.transfer.SettingsValues
import dev.tasty.android.settings.transfer.Steps
import dev.tasty.android.settings.transfer.Store
import dev.tasty.android.settings.transfer.TransferOutcome
import dev.tasty.android.settings.transfer.TransferResult
import dev.tasty.android.settings.transfer.TransferState
import dev.tasty.android.settings.transfer.UnfinishedImport
import dev.tasty.android.settings.transfer.UnreadReason
import dev.tasty.android.settings.transfer.UnreadSection
import dev.tasty.android.settings.transfer.Work
import dev.tasty.android.settings.transfer.desktopDocument
import dev.tasty.android.settings.transfer.desktopSection
import dev.tasty.android.ui.ScreenShots.shot
import dev.tasty.android.ui.SettingsScreen
import dev.tasty.android.ui.theme.TastyTheme
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.CoroutineScope
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Saves the pages of Import and export as screenshots ([dev.tasty.android.ui.ScreenShots]) for the
 * review of the screens, in every state they can be in.
 */
@RunWith(AndroidJUnit4::class)
class TransferShotsTest {
    @get:Rule
    val rule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val settings = AppSettings.of(context)
    private val imports = SettingsImport(settings, LanguageSetting(Store("en"), null))
    private val files = FakeFiles()
    private val steps = Steps()
    private val all = ExportedSection.entries.toSet()
    private val late = Work(1, 0)
    private var transfer by mutableStateOf<SettingsTransfer?>(null)

    private fun text(
        id: Int,
        vararg args: Any,
    ) = context.getString(id, *args)

    @Before
    fun settle() {
        putBack()
        settings.updateLayouts { Layouts(listOf(upright, across)) }
    }

    @After
    fun putBack() {
        settings.firstControls()
        settings.saveKeys(Keybindings.DEFAULT)
        settings.updateLayouts { Layouts() }
        settings.keyDraft.value = null
    }

    private val upright = Layout("1", "Portrait", LayoutSetup.defaultFor(false, 360))
    private val across = Layout("2", "Landscape", LayoutSetup.defaultFor(true, 800))

    /** Opens Settings anew with [state], which stays: nothing goes on by itself. */
    private fun show(state: TransferState) {
        val first = transfer == null
        transfer = SettingsTransfer(settings, imports, files, { SAVED }, CoroutineScope(steps), state)
        if (first) {
            rule.setContent {
                TastyTheme(darkTheme = true) {
                    key(transfer) {
                        val below = Modifier.windowInsetsPadding(WindowInsets.statusBars)
                        SettingsScreen(onClose = {}, modifier = below, transfer = checkNotNull(transfer))
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun find(name: String): SemanticsNodeInteraction {
        if (rule.onAllNodesWithText(name).fetchSemanticsNodes().isEmpty()) {
            rule.onNode(hasScrollAction()).performScrollToNode(hasText(name))
        }
        return rule.onAllNodesWithText(name).onLast()
    }

    private fun tap(id: Int) {
        find(text(id)).performClick()
        rule.waitForIdle()
    }

    /** Saves [name] with the finger still on [node]. */
    private fun pressed(
        name: String,
        node: SemanticsNodeInteraction,
    ) {
        node.performTouchInput { down(center) }
        rule.mainClock.advanceTimeBy(PRESS_MS)
        shot(name)
        node.performTouchInput { cancel() }
    }

    private fun page(
        name: String,
        state: TransferState,
    ) {
        show(state)
        tap(R.string.settings_transfer)
        shot("transfer-$name")
    }

    private fun results(vararg outcomes: TransferOutcome) =
        outcomes.mapIndexed { i, outcome -> TransferResult(i + 10L, outcome) }

    private fun out(vararg outcomes: TransferOutcome) = TransferState(exports = results(*outcomes))

    private fun into(vararg outcomes: TransferOutcome) = TransferState(imports = results(*outcomes))

    private val saved = TransferOutcome.Exported(FILE, LeftOut.NONE)

    private fun failed(name: String = FILE) = TransferOutcome.ExportFailed(name, "No space left on device")

    private fun notApplied(
        name: String? = FILE,
        why: ImportFailure = ImportFailure.Cancelled,
        earlier: Boolean = false,
    ) = TransferOutcome.ImportFailed(name, why, earlier)

    private fun notRead(
        problem: ReadProblem,
        name: String = FILE,
    ) = into(TransferOutcome.NotRead(name, problem))

    private val leftOut =
        LeftOut(listOf(ExportedSection.Layouts), icons = 2, repaired = listOf(ExportedSection.KeyRemote))
    private val pending = UnfinishedImport(FILE)
    private val earlierClosed
        get() =
            into(notApplied(why = ImportFailure.NotStarted))
                .copy(unfinished = UnfinishedImport("tasty-tablet.toml"))

    @Test
    fun thePageAndItsResults() {
        page("page", TransferState())
        pressed("transfer-pressed", find(text(R.string.transfer_import)))
        page("exported", out(saved))
        page("imported", into(TransferOutcome.Imported(false)))
        page("reading", TransferState(reading = late))
        page("saving", TransferState(saving = listOf(late)))
        page("export-failed", out(failed()))
        page("export-out", out(TransferOutcome.Exported(FILE, leftOut)))
        val changed = listOf(ExportedSection.EasyControls, ExportedSection.KeyRemote)
        page("export-changed", out(TransferOutcome.Exported(FILE, LeftOut(emptyList(), 0, changed))))
        page("unseen-saved", out(TransferOutcome.Exported("tasty-tablet.toml", LeftOut.NONE), failed()))
        page("unseen-failed", out(failed("tasty-tablet.toml"), failed()))
        page("two-results", out(failed()).copy(imports = into(TransferOutcome.Imported(false)).imports))
        page("changed", into(notApplied(why = ImportFailure.SettingsChanged)))
        page("over", notRead(ReadProblem.TooLarge))
        page("damaged", notRead(ReadProblem.Damaged))
        page("not-settings", notRead(ReadProblem.NotSettings, "tasty-settings.json"))
        page("newer", notRead(ReadProblem.Newer))
        page("unreadable", notRead(ReadProblem.Unreadable))
    }

    @Test
    fun importsThatHadNotEnded() {
        page("unfinished", TransferState(unfinished = pending))
        page("unfinished-trying", TransferState(unfinished = pending.copy(trying = late)))
        page("unfinished-later", notRead(ReadProblem.Unreadable).copy(unfinished = pending))
        page("unfinished-cancelled", into(notApplied()))
        page("unfinished-start", into(notApplied(name = null)))
        page("earlier-closed", earlierClosed)
        page("imported-earlier", into(TransferOutcome.Imported(true)))
        page("unfinished-earlier", into(TransferOutcome.EarlierCancelled).copy(unfinished = pending))
        page("earlier-unseen", into(TransferOutcome.Imported(false), TransferOutcome.EarlierCancelled))
        show(notRead(ReadProblem.Unreadable))
        shot("transfer-waiting")
        pressed("transfer-waiting-pressed", find(text(R.string.settings_transfer)))
    }

    private fun export(
        name: String,
        form: ExportForm = ExportForm(all),
    ) {
        show(TransferState())
        tap(R.string.settings_transfer)
        // The page opens over the state, which has none by then.
        checkNotNull(transfer).let { now ->
            tap(R.string.transfer_export)
            now.closeExport()
            now.openExport(form)
        }
        rule.waitForIdle()
        shot("transfer-export-$name")
    }

    @Test
    fun whatGoesOut() {
        export("all")
        pressed("transfer-export-row-pressed", find(text(R.string.size_title)))
        export("two-left", ExportForm(all - ExportedSection.Language - ExportedSection.KeyRemote))
        export("none", ExportForm(emptySet()))
        export("over", OVER)
        settings.keyDraft.value = settings.keys.value
        export("draft")
        settings.keyDraft.value = null
        export("not-made", ExportForm(all, problem = ExportProblem.NotMade(null)))
        export("none-out", ExportForm(setOf(ExportedSection.Layouts), problem = ExportProblem.NothingLeft))
    }

    /** The import of [bytes], read as the page does it. */
    private fun held(
        bytes: ByteArray,
        into: SettingsImport = imports,
    ): HeldImport {
        files.contents[FILE] = bytes
        val reader = SettingsTransfer(settings, into, files, { SAVED }, CoroutineScope(steps))
        reader.read(files.uri(FILE))
        steps.run()
        return checkNotNull(reader.state.value.held) { "${reader.state.value.imports}" }
    }

    /** What this app saved elsewhere: a change in each part but the last. */
    private fun own(): HeldImport = held(SettingsDocuments.write(SAVED, ownValues(), all) { null }.bytes)

    /**
     * The same from an older version, which does not have three actions whose keys are others here. A new
     * tab uses the default key of one of them, there and here.
     */
    private fun older(): HeldImport {
        val tab = Keybindings.DEFAULT.with(AppAction.NewTab, Keybindings.DEFAULT[AppAction.NewWorkspace])
        val gone = listOf(AppAction.NewWorkspace, AppAction.CloseTab, AppAction.RenameTab)
        val values = ownValues().copy(keys = tab.with(AppAction.NewWorkspace, emptyList()))
        val written = SettingsDocuments.write(SAVED.copy(appVersion = "0.3.0"), values, all) { null }
        val lines = String(written.bytes).lines()
        val left = lines.filterNot { line -> gone.any { line.startsWith("${it.id} =") } }
        check(left.size == lines.size - gone.size) { lines.joinToString("\n") }
        val here = gone.foldIndexed(tab) { i, keys, action -> keys.with(action, listOf(KeyChord(key = "f${i + 5}"))) }
        settings.saveKeys(here)
        return held(left.joinToString("\n").toByteArray()).also { settings.saveKeys(Keybindings.DEFAULT) }
    }

    /** What [make] gives while none of [actions] has a key here. */
    private fun withoutKeys(
        actions: List<AppAction>,
        make: () -> HeldImport,
    ): HeldImport {
        settings.saveKeys(actions.fold(Keybindings.DEFAULT) { keys, action -> keys.with(action, emptyList()) })
        return make().also { settings.saveKeys(Keybindings.DEFAULT) }
    }

    /** A language that follows the device, where the app has one of its own. */
    private fun follow(): HeldImport {
        val korean = SettingsImport(settings, LanguageSetting(Store("ko"), null))
        val values = korean.values().copy(language = AppLanguage.Device)
        val written = SettingsDocuments.write(SAVED, values, setOf(ExportedSection.Language)) { null }
        return held(written.bytes, korean)
    }

    /** Floating keys with other rows and columns than here. */
    private fun pad(): HeldImport {
        val now = imports.values()
        val keys = List(11) { PadKey(KeyChord(key = "f${it + 1}"), null) }
        val values = now.copy(pad = FloatingKeys(3, 4, keys + null))
        return held(SettingsDocuments.write(SAVED, values, setOf(ExportedSection.KeyRemote)) { null }.bytes)
    }

    private fun ownValues(): SettingsValues {
        val desk =
            LayoutSetup.of(
                mapOf(
                    Edge.Left to LayoutBay(on = true, widgets = listOf(BayWidget.Workspaces)),
                    Edge.Bottom to LayoutBay(on = true, widgets = listOf(BayWidget.Buttons)),
                ),
                pad = false,
            )
        val now = imports.values()
        return now.copy(
            language = AppLanguage.Listed.Korean,
            keys = now.keys.with(AppAction.NewTab, listOf(KeyChord(alt = true, key = "y"))),
            easy = EasyControls(now.easy.buttons.dropLast(1)),
            layouts =
                Layouts(
                    listOf(
                        upright,
                        Layout("3", "Desk", desk),
                        Layout("4", "One hand", LayoutSetup.of(easy = false, list = true)),
                    ),
                ),
        )
    }

    private val unread =
        listOf(
            UnreadSection("workspace_groups", UnreadReason.Unknown),
            UnreadSection("key_remote", UnreadReason.Newer),
            UnreadSection("easy_controls", UnreadReason.IconTooLarge),
        )

    /** What the desktop app on a Mac saved, with [OTHER] parts and some that cannot be read. */
    private fun mixed(): HeldImport {
        val keys =
            "[keybindings.actions]\nnew_tab = [\"meta+t\"]\nclose_tab = [\"meta+w\"]\nrename_tab = []\n" +
                "split_vertical = [\"meta+d\"]\nzoom_in = [\"meta+=\"]\n" +
                // The default keys of two actions it does not have.
                "close_surface = [\"alt+e\", \"alt+shift+e\"]"
        val text =
            desktopDocument("language", "[language]\ncode = \"en\"", platform = "macos") +
                desktopSection("keybindings", keys, platform = "macos") +
                OTHER.joinToString("") { desktopSection(it, "[$it]", platform = "macos") }
        settings.keyDraft.value = settings.keys.value
        val here =
            listOf(AppAction.NewWorkspace, AppAction.CloseWorkspace, AppAction.ClosePane, AppAction.SplitSurfaceRight)
        val held = withoutKeys(here) { held(text.toByteArray()) }
        settings.keyDraft.value = null
        return held.copy(unread = unread)
    }

    private fun import(
        name: String,
        held: HeldImport,
    ) {
        show(TransferState(held = held))
        tap(R.string.settings_transfer)
        shot("transfer-preview-$name")
    }

    private fun showChanges(
        section: Int,
        name: String,
    ) {
        val button = text(R.string.transfer_show, text(section))
        rule.onNodeWithContentDescription(button).performClick()
        rule.waitForIdle()
        shot("transfer-preview-$name")
        rule.onNodeWithContentDescription(text(R.string.page_back)).performClick()
        rule.waitForIdle()
    }

    @Test
    fun whatComesIn() {
        val own = own()
        import("own", own)
        pressed("transfer-preview-apply-pressed", find(text(R.string.btn_apply)))
        val show = text(R.string.transfer_show, text(R.string.settings_keys))
        pressed("transfer-preview-show-pressed", rule.onNodeWithContentDescription(show))
        showChanges(R.string.settings_language, "language-changes")
        showChanges(R.string.size_title, "layouts")
        showChanges(R.string.settings_keys, "keys")
        import("easy-row", own)
        find(text(R.string.a11y_easy))
        showChanges(R.string.a11y_easy, "easy")
        import("older", older())
        import("pad-row", pad())
        showChanges(R.string.pad_name, "pad")
        import("follow-row", follow())
        showChanges(R.string.settings_language, "follow")
        import("one", own.copy(chosen = own.chosen - ExportedSection.Layouts))
        import("none-picked", own.copy(chosen = emptySet()))
        val differ = listOf(ExportedSection.Keybindings, ExportedSection.EasyControls)
        import("updated", own.copy(note = ImportNote.Updated(differ, earlierCancelled = false)))
        import("failed", own.copy(note = ImportNote.Failed(earlierCancelled = false)))
        import("earlier", own.copy(note = ImportNote.EarlierPending))
        import("applying", own.copy(applying = late))
        val french = desktopDocument("language", "[language]\ncode = \"fr\"", platform = "android")
        import("language", held(french.toByteArray()))
    }

    @Test
    fun whatComesInFromElsewhere() {
        val mixed = mixed()
        import("mixed", mixed)
        find(text(R.string.transfer_unused))
        shot("transfer-preview-mixed-end")
        tap(R.string.transfer_unused)
        shot("transfer-preview-unused")
        import("none", mixed.copy(items = emptyList(), chosen = emptySet()))
        val same = held(SettingsDocuments.write(SAVED, imports.values(), all) { null }.bytes)
        import("same", same)
        import("same-mixed", same.copy(unread = unread, unused = mixed.unused))
        val layouts = same.items.filter { it.section == ExportedSection.Layouts }
        import("layouts-same", same.copy(items = layouts, chosen = setOf(ExportedSection.Layouts)))
        import("same-earlier", same.copy(note = ImportNote.EarlierCancelled))
    }

    /** The places whose words are long in some language; run in each of them. */
    @Test
    fun inThisLanguage() {
        val own = own()
        val mixed = mixed()
        page("l-newer", notRead(ReadProblem.Newer))
        show(notRead(ReadProblem.Unreadable))
        shot("transfer-l-waiting")
        page("l-reading", TransferState(unfinished = pending, reading = late))
        page("l-saving", TransferState(saving = listOf(late)))
        page("l-export-failed", out(failed()))
        page("l-export-out", out(TransferOutcome.Exported(FILE, leftOut)))
        page("l-two", out(failed()).copy(imports = into(TransferOutcome.Imported(true)).imports))
        page("l-changed", into(notApplied(why = ImportFailure.SettingsChanged, earlier = true)))
        page("l-earlier-closed", earlierClosed)
        page("l-over", notRead(ReadProblem.TooLarge))
        page("l-damaged", notRead(ReadProblem.Damaged))
        export("l-not-made", ExportForm(all, problem = ExportProblem.NotMade(null)))
        export("l-none-out", ExportForm(all, problem = ExportProblem.NothingLeft))
        settings.keyDraft.value = settings.keys.value
        export("l-over", OVER)
        settings.keyDraft.value = null
        val differ = listOf(ExportedSection.Keybindings, ExportedSection.EasyControls)
        val french =
            held(desktopDocument("language", "[language]\ncode = \"fr\"", platform = "android").toByteArray())
        import("l-updated", french.copy(note = ImportNote.Updated(differ, earlierCancelled = false)))
        import("l-earlier", own.copy(note = ImportNote.EarlierPending))
        import("l-applying", own.copy(applying = late))
        import("l-failed", own.copy(note = ImportNote.Failed(earlierCancelled = false)))
        import("l-mixed", mixed)
        find(text(R.string.transfer_unused))
        shot("transfer-preview-l-mixed-end")
        tap(R.string.transfer_unused)
        shot("transfer-preview-l-unused")
        import("l-none", mixed.copy(items = emptyList(), chosen = emptySet()))
        val same = held(SettingsDocuments.write(SAVED, imports.values(), all) { null }.bytes)
        import("l-same", same)
        import("l-own", own)
        showChanges(R.string.settings_keys, "l-keys")
        import("l-own-again", own)
        find(text(R.string.a11y_easy))
        showChanges(R.string.a11y_easy, "l-easy")
        import("l-older", older())
        import("l-pad-row", pad())
        showChanges(R.string.pad_name, "l-pad")
    }

    private companion object {
        const val FILE = "tasty-settings.toml"
        const val PRESS_MS = 300L
        const val KIB = 1024L
        const val MIB = KIB * KIB
        val OVER =
            ExportForm(
                ExportedSection.entries.toSet(),
                problem = ExportProblem.TooLarge(MIB * 46 / 10),
                sizes =
                    mapOf(
                        ExportedSection.Language to KIB,
                        ExportedSection.Layouts to 2 * KIB,
                        ExportedSection.Keybindings to 3 * KIB,
                        ExportedSection.EasyControls to MIB * 31 / 10,
                        ExportedSection.KeyRemote to MIB * 3 / 2,
                    ),
            )

        /** The parts Android does not use. */
        val OTHER =
            listOf(
                "general",
                "appearance",
                "theme",
                "bars",
                "terminal_input",
                "notification",
                "accessibility",
                "overlay",
                "modifier_hint",
                "remote_attach",
                "task_pipeline",
                "anomaly_detection",
                "child_graph",
                "performance",
                "plugin_settings",
            )
    }
}
