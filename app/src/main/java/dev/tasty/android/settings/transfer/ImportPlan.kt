package dev.tasty.android.settings.transfer

import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.Keybindings
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.UserIcon
import uniffi.tasty_account.EasyControlsSection
import uniffi.tasty_account.KeyRemoteSection
import uniffi.tasty_account.KeybindingsSection
import uniffi.tasty_account.LanguageSection
import uniffi.tasty_account.LayoutsSection
import uniffi.tasty_account.ReadSection
import uniffi.tasty_account.SettingsSection
import java.util.UUID

/**
 * What an import does, worked out before anything changes. The preview shows it, and applying the
 * import works it out again from the settings of that moment.
 */
class ImportPlan(
    /** The settings after the import. What no chosen section holds, or holds as it is now, is as before. */
    val next: SettingsValues,
    /** The SVGs to keep with [next], each under a file name no icon has. */
    val svgs: List<ReceivedSvg>,
    /**
     * How many changes each chosen section makes: one for each action with other keys and for each
     * layout that is added, and one for the language, Easy controls or the key remote as a whole.
     */
    val changes: Map<ExportedSection, Int>,
    /** What each chosen section shows of itself, in the order of [ExportedSection]. */
    val items: List<ImportItem>,
)

/** The section of the settings this one is. */
val SettingsSection.kind: ExportedSection
    get() =
        when (this) {
            is SettingsSection.Language -> ExportedSection.Language
            is SettingsSection.Keybindings -> ExportedSection.Keybindings
            is SettingsSection.EasyControls -> ExportedSection.EasyControls
            is SettingsSection.KeyRemote -> ExportedSection.KeyRemote
            is SettingsSection.Layouts -> ExportedSection.Layouts
        }

/**
 * The plan to put the [chosen] sections of [received] in place of the same parts of [now]. Received
 * layouts are the exception: they join the spare ones. [svg] gives the bytes of an icon file the
 * app has, and [newFile] a file name no icon has. [draft] says whether there are edits of keys that
 * are not saved.
 */
fun planImport(
    received: List<ReadSection>,
    chosen: Set<ExportedSection>,
    now: SettingsValues,
    svg: (String) -> ByteArray?,
    rules: ImportRules,
    draft: Boolean = false,
    newFile: () -> String = { "${UUID.randomUUID()}.svg" },
): ImportPlan {
    val taken = received.filter { it.section.kind in chosen }.sortedBy { it.section.kind }
    val planning = Planning(now, svg, rules, newFile)
    for (read in taken) {
        when (val section = read.section) {
            is SettingsSection.Language -> planning.language(section.values)
            is SettingsSection.Keybindings -> planning.keys(section.values)
            is SettingsSection.EasyControls -> planning.easy(section.values, NO_BUTTONS in read.defaulted)
            is SettingsSection.KeyRemote -> planning.pad(section.values)
            is SettingsSection.Layouts -> planning.layouts(section.values)
        }
    }
    return planning.plan(taken, draft)
}

/** The path of the list of buttons, as a section names it when its document does not have it. */
private const val NO_BUTTONS = "easy_controls.buttons"

/** The sections planned so far. */
private class Planning(
    private val now: SettingsValues,
    private val svg: (String) -> ByteArray?,
    private val rules: ImportRules,
    private val newFile: () -> String,
) {
    private var next = now
    private val svgs = mutableListOf<ReceivedSvg>()
    private val counts = mutableMapOf<ExportedSection, Int>()
    private val changes = mutableMapOf<ExportedSection, SectionChanges>()
    private val resets = mutableMapOf<ExportedSection, Int>()
    private var defaultsTaken = 0

    fun language(section: LanguageSection) {
        val language: AppLanguage = section.toLanguage()
        next = next.copy(language = language)
        counts[ExportedSection.Language] = if (language == now.language) 0 else 1
        changes[ExportedSection.Language] = SectionChanges.Language(now.language, language, section.unknownCode())
    }

    fun keys(section: KeybindingsSection) {
        val keys: Keybindings = rules.filled(section).toKeybindings()
        val changed = keys.changedFrom(now.keys).map { KeyChange(it, now.keys[it], keys[it]) }
        val (reset, taken) =
            changed.filter { it.action.id !in section.actions }.partition { it.next == Keybindings.DEFAULT[it.action] }
        resets[ExportedSection.Keybindings] = reset.size
        defaultsTaken = taken.size
        next = next.copy(keys = keys)
        counts[ExportedSection.Keybindings] = changed.size
        changes[ExportedSection.Keybindings] = SectionChanges.Keys(changed)
    }

    /** With [defaults] the document has no buttons at all, and [section] has the first ones. */
    fun easy(
        section: EasyControlsSection,
        defaults: Boolean,
    ) {
        val received = section.toEasyControls(newFile)
        val drawn = SectionChanges.Buttons(drawn(now.easy).buttons, drawn(received.value, received.svgs).buttons)
        val same = drawn.now == drawn.next
        counts[ExportedSection.EasyControls] = if (same) 0 else 1
        changes[ExportedSection.EasyControls] = drawn
        if (same) return
        if (defaults) resets[ExportedSection.EasyControls] = 1
        next = next.copy(easy = next.easy.copy(buttons = received.value.buttons))
        keep(received.svgs)
    }

    fun pad(section: KeyRemoteSection) {
        val received = section.toFloatingKeys(newFile)
        val drawn = SectionChanges.Pad(drawn(now.pad), drawn(received.value, received.svgs))
        val same = drawn.now == drawn.next
        counts[ExportedSection.KeyRemote] = if (same) 0 else 1
        changes[ExportedSection.KeyRemote] = drawn
        if (same) return
        next = next.copy(pad = received.value)
        keep(received.svgs)
    }

    fun layouts(section: LayoutsSection) {
        val here: Layouts = now.layouts
        val addition = rules.addition(section, here.active + here.spare)
        val added = addition.add.map { it.toLayout() }
        next = next.copy(layouts = here.withSpares(added))
        counts[ExportedSection.Layouts] = added.size
        changes[ExportedSection.Layouts] =
            SectionChanges.Layouts(added.map { AddedLayout(it.name, it.setup) }, addition.skipped.toInt())
    }

    fun plan(
        taken: List<ReadSection>,
        draft: Boolean,
    ) = ImportPlan(next, svgs, counts, taken.map { item(it, draft) })

    private fun item(
        read: ReadSection,
        draft: Boolean,
    ): ImportItem {
        val kind = read.section.kind
        val keys = kind == ExportedSection.Keybindings
        return ImportItem(
            section = kind,
            count = counts.getValue(kind),
            reset = resets[kind] ?: 0,
            defaultTaken = if (keys) defaultsTaken else 0,
            dropped = read.dropped.size,
            changes = changes.getValue(kind),
            draft = keys && draft,
        )
    }

    /** The icons nothing uses any more stay in the list until the next sweep, as after any other change. */
    private fun keep(received: List<ReceivedSvg>) {
        svgs += received
        next =
            next.copy(easy = next.easy.copy(icons = next.easy.icons + received.associate { it.icon.file to it.icon }))
    }

    /*
     * An icon file has another name on every device, so buttons and keys are compared with each file
     * name replaced by what the icon draws.
     */

    private fun drawn(
        easy: EasyControls,
        received: List<ReceivedSvg>? = null,
    ): EasyControls = AppSettings.renameIcons(easy, drawings(easy.usedIcons(), received))

    private fun drawn(
        pad: FloatingKeys,
        received: List<ReceivedSvg>? = null,
    ): FloatingKeys = AppSettings.renameIcons(pad, drawings(pad.usedIcons(), received))

    /** What each of [files] draws: one of [received], or without them an icon the app has. */
    private fun drawings(
        files: Set<String>,
        received: List<ReceivedSvg>?,
    ): Map<String, String> {
        val icons =
            received?.associate { it.icon.file to (it.icon to it.bytes) }
                ?: files.mapNotNull { file -> kept(file)?.let { file to it } }.toMap()
        // One character for each byte, so equal text is equal bytes.
        return icons.mapValues { (_, icon) -> "${icon.first.colored} ${String(icon.second, Charsets.ISO_8859_1)}" }
    }

    private fun kept(file: String): Pair<UserIcon, ByteArray>? {
        val icon = now.easy.icons[file] ?: return null
        return svg(file)?.let { icon to it }
    }
}
