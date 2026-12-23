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
        override fun filled(received: KeybindingsSection) =
            KeybindingsSection(Keybindings.DEFAULT.toSection().actions + received.actions)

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
        assertEquals(1, plan.skippedLayouts)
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
        assertEquals(1, plan.skippedLayouts)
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

    @Test
    fun actionsWithoutKeysInTheDocumentAreCountedAsDefaults() {
        val section = KeybindingsSection(mapOf("new_tab" to emptyList()))
        val plan = plan(listOf(read(SettingsSection.Keybindings(section))))
        assertEquals(AppAction.BINDABLE - AppAction.NewTab, plan.defaultKeys)
        assertEquals(1, plan.changes[ExportedSection.Keybindings])
        assertEquals(emptyList<AppAction>(), plan(sections(now)).defaultKeys)
    }

    @Test
    fun anUnknownLanguageFollowsTheDevice() {
        val plan = plan(listOf(read(SettingsSection.Language(LanguageSection("tlh")))))
        assertEquals("tlh", plan.unknownLanguage)
        assertEquals(AppLanguage.Device, plan.next.language)
        assertNull(plan(sections(other)).unknownLanguage)
    }

    @Test
    fun whatWasLeftOutOrMissingIsReportedForTheChosenSectionsOnly() {
        val lost = DroppedValue("language.x", ValueKind.UNKNOWN_KEY, DropReason.UNKNOWN)
        val hidden = DroppedValue("layouts.x", ValueKind.UNKNOWN_KEY, DropReason.UNKNOWN)
        val received =
            listOf(
                read(SettingsSection.Language(LanguageSection(null)), listOf(lost), listOf("language.code")),
                read(SettingsSection.Layouts(LayoutsSection(emptyList())), listOf(hidden), listOf("layouts.layouts")),
            )
        val plan = plan(received, setOf(ExportedSection.Language))
        assertEquals(listOf(lost), plan.dropped)
        assertEquals(listOf("language.code"), plan.defaulted)
    }
}
