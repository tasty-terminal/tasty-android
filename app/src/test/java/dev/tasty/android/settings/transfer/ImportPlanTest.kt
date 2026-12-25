package dev.tasty.android.settings.transfer

import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.IconRef
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.Keybindings
import dev.tasty.android.settings.Layout
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.PadKey
import dev.tasty.android.settings.QuickEntry
import dev.tasty.android.settings.UserIcon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import uniffi.tasty_account.DropReason
import uniffi.tasty_account.DroppedValue
import uniffi.tasty_account.KeybindingsSection
import uniffi.tasty_account.LanguageSection
import uniffi.tasty_account.LayoutAddition
import uniffi.tasty_account.LayoutsSection
import uniffi.tasty_account.ReadSection
import uniffi.tasty_account.SettingsSection
import uniffi.tasty_account.ValueKind

/** What an import would change, before it changes anything. */
class ImportPlanTest {
    private val files = mapOf("a.svg" to "<svg>a</svg>".toByteArray(), "b.svg" to "<svg>b</svg>".toByteArray())
    private val setup = LayoutSetup.of()
    private val now =
        SettingsValues(
            language = AppLanguage.Device,
            keys = Keybindings.DEFAULT,
            easy =
                EasyControls(
                    listOf(QuickEntry.Menu(1, listOf(run("a.svg")))),
                    files.keys.associateWith { UserIcon(it, colored = false) },
                ),
            pad = FloatingKeys(1, 1, listOf(PadKey(KeyChord(key = "up"), IconRef.User("b.svg")))),
            layouts =
                Layouts(
                    active = listOf(Layout("1", "desk", setup)),
                    spare = listOf(Layout("2", "old", setup.with(list = true))),
                ),
        )

    /** The rules of the document library, as far as these tests need them. */
    private object Rules : ImportRules {
        override fun filled(received: KeybindingsSection): KeybindingsSection {
            val used = received.actions.values.flatten()
            val free =
                Keybindings.DEFAULT
                    .toSection()
                    .actions
                    .mapValues { (_, keys) -> keys - used }
            return KeybindingsSection(free + received.actions)
        }

        override fun addition(
            received: LayoutsSection,
            existing: List<Layout>,
        ): LayoutAddition {
            val (same, new) = received.layouts.partition { new -> existing.any { it.setup == new.toLayout().setup } }
            return LayoutAddition(new, same.size.toULong())
        }
    }

    private fun run(file: String) = QuickEntry.Run(AppAction.NewTab, icon = IconRef.User(file))

    private fun read(
        section: SettingsSection,
        dropped: List<DroppedValue> = emptyList(),
        defaulted: List<String> = emptyList(),
    ) = ReadSection(section, dropped, defaulted)

    /** Every section of [values], as a document of another device has them. */
    private fun sections(
        values: SettingsValues,
        svg: Map<String, ByteArray> = files,
    ) = listOf(
        read(SettingsSection.Language(languageSection(values.language.stored))),
        read(SettingsSection.Keybindings(values.keys.toSection())),
        read(SettingsSection.EasyControls(values.easy.toSection(svg::get).section)),
        read(SettingsSection.KeyRemote(values.pad.toSection(values.easy.icons, svg::get).section)),
        read(SettingsSection.Layouts(values.layouts.active.toSection())),
    )

    private fun plan(
        received: List<ReadSection>,
        chosen: Set<ExportedSection> = ExportedSection.entries.toSet(),
    ): ImportPlan {
        var made = 0
        return planImport(received, chosen, now, files::get, Rules) { "new${made++}.svg" }
    }

    private val other =
        SettingsValues(
            language = AppLanguage.Listed.Korean,
            keys =
                Keybindings.DEFAULT
                    .with(AppAction.NewTab, emptyList())
                    .with(AppAction.RenameTab, listOf(KeyChord(key = "f3"))),
            easy = EasyControls(listOf(run("b.svg")), now.easy.icons),
            pad = FloatingKeys(1, 1, listOf(PadKey(KeyChord(key = "up"), IconRef.User("a.svg")))),
            layouts = Layouts(listOf(Layout("1", "desk", setup.with(pad = false)), Layout("2", "same", setup))),
        )

    @Test
    fun theSettingsOfThisMomentChangeNothing() {
        val plan = plan(sections(now))
        assertEquals(ExportedSection.entries.associateWith { 0 }, plan.changes)
        assertEquals(now, plan.next)
        assertEquals(0, plan.svgs.size)
        assertEquals(1, plan.show<SectionChanges.Layouts>().skipped)
    }

    @Test
    fun eachSectionCountsItsChanges() {
        val plan = plan(sections(other))
        assertEquals(
            mapOf(
                ExportedSection.Language to 1,
                ExportedSection.Keybindings to 2,
                ExportedSection.EasyControls to 1,
                ExportedSection.KeyRemote to 1,
                ExportedSection.Layouts to 1,
            ),
            plan.changes,
        )
        assertEquals(1, plan.show<SectionChanges.Layouts>().skipped)
        assertEquals(other.language, plan.next.language)
        assertEquals(other.keys, plan.next.keys)
        assertEquals(
            listOf(IconRef.User("new0.svg")),
            plan.next.easy.buttons
                .map { it.icon },
        )
        assertEquals(
            IconRef.User("new1.svg"),
            plan.next.pad
                .at(0, 0)
                ?.icon,
        )
        assertEquals(listOf("new0.svg", "new1.svg"), plan.svgs.map { it.icon.file })
        assertEquals(files.keys + setOf("new0.svg", "new1.svg"), plan.next.easy.icons.keys)
    }

    @Test
    fun addedLayoutsAreTheFirstSparesAndTheOthersStay() {
        val layouts = plan(sections(other)).next.layouts
        assertEquals(now.layouts.active, layouts.active)
        assertEquals(listOf("desk", "old"), layouts.spare.map { it.name })
        assertEquals(setup.with(pad = false), layouts.spare.first().setup)
        assertNotEquals("1", layouts.spare.first().id)
    }

    @Test
    fun aSectionThatIsNotChosenIsAsBefore() {
        for (kind in ExportedSection.entries) {
            val plan = plan(sections(other), setOf(kind))
            assertEquals(setOf(kind), plan.changes.keys)
            val next = plan.next
            if (kind != ExportedSection.Language) assertEquals(now.language, next.language)
            if (kind != ExportedSection.Keybindings) assertEquals(now.keys, next.keys)
            if (kind != ExportedSection.EasyControls) assertEquals(now.easy.buttons, next.easy.buttons)
            if (kind != ExportedSection.KeyRemote) assertEquals(now.pad, next.pad)
            if (kind != ExportedSection.Layouts) assertSame(now.layouts, next.layouts)
        }
        assertEquals(now, plan(sections(other), emptySet()).next)
    }

    @Test
    fun anIconIsTheSameWhenItDrawsTheSame() {
        val renamed =
            now.copy(
                easy = EasyControls(listOf(QuickEntry.Menu(1, listOf(run("x")))), mapOf("x" to UserIcon("x", false))),
            )
        val only = setOf(ExportedSection.EasyControls)
        val same = plan(sections(renamed, mapOf("x" to files.getValue("a.svg"))), only)
        assertEquals(0, same.changes.values.single())
        assertEquals(now, same.next)
        val drawn = plan(sections(renamed, mapOf("x" to files.getValue("b.svg"))), only)
        assertEquals(1, drawn.changes.values.single())
        val colors = renamed.copy(easy = renamed.easy.copy(icons = mapOf("x" to UserIcon("x", true))))
        assertEquals(1, plan(sections(colors, mapOf("x" to files.getValue("a.svg"))), only).changes.values.single())
    }

    private fun item(
        received: ReadSection,
        here: SettingsValues = now,
    ) = planImport(listOf(received), ExportedSection.entries.toSet(), here, files::get, Rules) { "new.svg" }
        .items
        .single()

    private fun resets(
        received: ReadSection,
        here: SettingsValues = now,
    ) = item(received, here).reset

    /** How many settings go back to their default, and how many actions lose default keys. */
    private fun missing(
        section: KeybindingsSection,
        here: Keybindings,
    ) = item(read(SettingsSection.Keybindings(section)), now.copy(keys = here)).let { it.reset to it.defaultTaken }

    @Test
    fun onlyKeysThatChangeAreCountedAsGoingBackToTheirDefault() {
        val missing = setOf(AppAction.NewTab, AppAction.RenameTab, AppAction.CloseTab).map { it.id }.toSet()
        val whole = Keybindings.DEFAULT.toSection()
        val section = whole.copy(actions = whole.actions - missing)
        val received = read(SettingsSection.Keybindings(section))
        val defaults = now.copy(keys = Keybindings.DEFAULT)
        assertEquals(0, resets(received, defaults))
        val changed = Keybindings.DEFAULT.with(AppAction.RenameTab, listOf(KeyChord(key = "f3")))
        assertEquals(1, resets(received, defaults.copy(keys = changed)))
        // A document without any keys is no setting of its own.
        val none = read(SettingsSection.Keybindings(KeybindingsSection(emptyMap())), defaulted = listOf("actions"))
        assertEquals(0, resets(none, defaults))
        assertEquals(1, resets(none, defaults.copy(keys = changed)))
    }

    /** What was saved gives [chords] to a new tab, and does not have a new workspace. */
    private fun withoutWorkspace(vararg chords: KeyChord): KeybindingsSection {
        val section = Keybindings.DEFAULT.with(AppAction.NewTab, chords.toList()).toSection()
        return section.copy(actions = section.actions - AppAction.NewWorkspace.id)
    }

    @Test
    fun aMissingActionWhoseDefaultKeyIsUsedDoesNotGoBackToIt() {
        val default = Keybindings.DEFAULT[AppAction.NewWorkspace].single()
        val taken = withoutWorkspace(default)
        val other = Keybindings.DEFAULT.with(AppAction.NewWorkspace, listOf(KeyChord(key = "f5")))
        assertEquals(0 to 1, missing(taken, other))
        assertEquals(1 to 0, missing(withoutWorkspace(KeyChord(key = "f6")), other))
        // The default is lost as well when it is what the action has now.
        assertEquals(0 to 1, missing(taken, Keybindings.DEFAULT))
        // It has no key now either: nothing changes.
        assertEquals(0 to 0, missing(taken, Keybindings.DEFAULT.with(AppAction.NewWorkspace, emptyList())))
    }

    /** No default of the app has two keys, so the rules are given one here that keeps one of them. */
    @Test
    fun aMissingActionThatEndsWithOtherKeysThanItsDefaultIsNoReset() {
        val left = KeyChord(key = "f7")
        val rules =
            object : ImportRules by Rules {
                override fun filled(received: KeybindingsSection): KeybindingsSection =
                    Keybindings.DEFAULT.with(AppAction.NewWorkspace, listOf(left)).toSection()
            }
        val received = read(SettingsSection.Keybindings(withoutWorkspace()))
        val item =
            planImport(listOf(received), setOf(ExportedSection.Keybindings), now, files::get, rules).items.single()
        assertEquals(0 to 1, item.reset to item.defaultTaken)
    }

    @Test
    fun missingButtonsAreOneSettingAndOnlyWhenTheyChange() {
        val first = SettingsSection.EasyControls(EasyControls.FIRST.toSection(files::get).section)
        val missing = listOf("easy_controls.buttons")
        assertEquals(1, resets(read(first, defaulted = missing)))
        assertEquals(0, resets(read(first)))
        assertEquals(0, resets(read(first, defaulted = missing), now.copy(easy = EasyControls.FIRST)))
    }

    @Test
    fun whatAnAddedLayoutLacksDoesNotGoBack() {
        val layouts = SettingsSection.Layouts(other.layouts.active.toSection())
        assertEquals(0, resets(read(layouts, defaulted = listOf("layouts.layout[0].place"))))
    }

    @Test
    fun anUnknownLanguageFollowsTheDevice() {
        val plan = plan(listOf(read(SettingsSection.Language(LanguageSection("tlh")))))
        assertEquals("tlh", plan.show<SectionChanges.Language>().unknown)
        assertEquals(AppLanguage.Device, plan.next.language)
        assertNull(plan(sections(other)).show<SectionChanges.Language>().unknown)
    }

    @Test
    fun followingTheDeviceIsAValueAndNoMissingSetting() {
        val follows = read(SettingsSection.Language(LanguageSection(null)), defaulted = listOf("language.code"))
        val korean = item(follows, now.copy(language = AppLanguage.Listed.Korean))
        assertEquals(1 to 0, korean.count to korean.reset)
        val changes = SectionChanges.Language(AppLanguage.Listed.Korean, AppLanguage.Device, unknown = null)
        assertEquals(changes, korean.changes)
        assertEquals(0, item(follows, now.copy(language = AppLanguage.Device)).count)
    }

    @Test
    fun whatWasLeftOutIsReportedForTheChosenSectionsOnly() {
        val lost = DroppedValue("language.x", ValueKind.UNKNOWN_KEY, DropReason.UNKNOWN)
        val hidden = DroppedValue("layouts.x", ValueKind.UNKNOWN_KEY, DropReason.UNKNOWN)
        val received =
            listOf(
                read(SettingsSection.Language(LanguageSection(null)), listOf(lost), listOf("language.code")),
                read(SettingsSection.Layouts(LayoutsSection(emptyList())), listOf(hidden), listOf("layouts.layouts")),
            )
        val plan = plan(received, setOf(ExportedSection.Language))
        val item = plan.items.single()
        assertEquals(listOf(ExportedSection.Language, 1, 0), listOf(item.section, item.dropped, item.reset))
    }

    @Test
    fun eachSectionShowsWhatItChangesInTheOrderOfTheSettings() {
        val items = plan(sections(other).reversed()).items
        assertEquals(ExportedSection.entries, items.map { it.section })
        assertEquals(listOf(1, 1, 2, 1, 1), items.map { it.count })
        val changes = items.associate { it.section to it.changes }
        assertEquals(
            SectionChanges.Language(AppLanguage.Device, AppLanguage.Listed.Korean, unknown = null),
            changes[ExportedSection.Language],
        )
        assertEquals(
            SectionChanges.Layouts(listOf(AddedLayout("desk", setup.with(pad = false))), skipped = 1),
            changes[ExportedSection.Layouts],
        )
        val keys = changes[ExportedSection.Keybindings] as SectionChanges.Keys
        assertEquals(setOf(AppAction.NewTab, AppAction.RenameTab), keys.changed.map { it.action }.toSet())
        for (change in keys.changed) {
            assertEquals(now.keys[change.action] to other.keys[change.action], change.now to change.next)
        }
    }

    @Test
    fun whatIsShownDoesNotDependOnNamesMadeAnew() {
        fun items(prefix: String): List<ImportItem> {
            var made = 0
            return planImport(sections(other), ExportedSection.entries.toSet(), now, files::get, Rules) {
                "$prefix${made++}.svg"
            }.items
        }
        assertEquals(items("a"), items("b"))
    }

    @Test
    fun unsavedEditsOfKeysBelongToTheKeysOnly() {
        val items =
            planImport(sections(now), ExportedSection.entries.toSet(), now, files::get, Rules, draft = true).items
        assertEquals(listOf(ExportedSection.Keybindings), items.filter { it.draft }.map { it.section })
    }

    private inline fun <reified T : SectionChanges> ImportPlan.show(): T =
        items
            .map {
                it.changes
            }.filterIsInstance<T>()
            .single()
}
