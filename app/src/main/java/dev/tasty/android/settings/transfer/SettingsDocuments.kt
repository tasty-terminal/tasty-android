package dev.tasty.android.settings.transfer

import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.Keybindings
import dev.tasty.android.settings.Layout
import dev.tasty.android.settings.Layouts
import uniffi.tasty_account.AndroidSection
import uniffi.tasty_account.AppCheckException
import uniffi.tasty_account.DocumentFailure
import uniffi.tasty_account.DocumentHeader
import uniffi.tasty_account.KeybindingsSection
import uniffi.tasty_account.LayoutAddition
import uniffi.tasty_account.LayoutsSection
import uniffi.tasty_account.LostValues
import uniffi.tasty_account.SaveInfo
import uniffi.tasty_account.SectionEntry
import uniffi.tasty_account.SectionFailure
import uniffi.tasty_account.SettingsDocument
import uniffi.tasty_account.SettingsSection
import uniffi.tasty_account.ValueProblem
import uniffi.tasty_account.WriteFailure
import uniffi.tasty_account.checkSection
import uniffi.tasty_account.fillActions
import uniffi.tasty_account.layoutAddition
import uniffi.tasty_account.limits
import uniffi.tasty_account.repairSection
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/** The settings that leave the app and enter it, as they are at one moment. */
data class SettingsValues(
    val language: AppLanguage,
    val keys: Keybindings,
    val easy: EasyControls,
    val pad: FloatingKeys,
    val layouts: Layouts,
)

/**
 * A document made from the settings. [repaired] has the paths of the values that were out of range
 * and changed in the document, [leftOut] the files of the user's icons that are not in it, [refused]
 * the sections that could not go into it, and [written] those that did.
 */
class WrittenDocument(
    val bytes: ByteArray,
    val repaired: List<String>,
    val leftOut: Set<String>,
    val refused: List<RefusedSection>,
    val written: List<ExportedSection>,
)

/** A [section] that could not be written because of the value at [path]. */
data class RefusedSection(
    val section: ExportedSection,
    val path: String,
    val problem: ValueProblem,
)

/** What a document has: its [header], and each section with whether the app can take it. */
class SettingsContents(
    val header: DocumentHeader,
    val sections: List<SectionEntry>,
)

/** Writes and reads settings documents. The calls block; call them off the main thread. */
object SettingsDocuments {
    /**
     * A document with the [chosen] sections of [values]; [svg] gives the bytes of an icon file. A
     * section that cannot be written is left out of it, and the settings themselves do not change.
     */
    @Throws(WriteFailure::class)
    fun write(
        info: SaveInfo,
        values: SettingsValues,
        chosen: Set<ExportedSection>,
        svg: (String) -> ByteArray?,
    ): WrittenDocument =
        written(values, chosen, svg) { sections -> SettingsDocument.create(info, sections).use { it.bytes() } }

    /**
     * The document [before] with the [chosen] sections of [values] in the place of its own, or added.
     * Its other sections keep their text, also those the app does not know. A section that cannot be
     * written stays as it is there.
     */
    @Throws(WriteFailure::class, DocumentFailure::class)
    fun overwrite(
        info: SaveInfo,
        values: SettingsValues,
        chosen: Set<ExportedSection>,
        svg: (String) -> ByteArray?,
        before: ByteArray,
    ): WrittenDocument =
        written(values, chosen, svg) { sections ->
            SettingsDocument.parse(before).use { old -> old.overwrite(info, sections).use { it.bytes() } }
        }

    /** What the document [before] loses when the [written] sections take the place of its own. */
    @Throws(DocumentFailure::class, AppCheckException::class)
    fun losses(
        before: ByteArray,
        written: List<ExportedSection>,
    ): SaveLosses =
        SettingsDocument.parse(before).use { document ->
            SaveLosses(
                lines =
                    document.overwriteWarnings(written.map { it.toLibrary() }, DocumentChecks).map { warning ->
                        val section = ExportedSection.entries.single { it.id == warning.section }
                        LostLine(section, warning.writtenBy, count(warning.lost))
                    },
                sections = document.listSections(DocumentChecks).map { it.name },
            )
        }

    private fun count(lost: List<LostValues>?): LostCount =
        when {
            lost == null -> {
                LostCount.Unknown
            }

            lost.isEmpty() -> {
                LostCount.None
            }

            else -> {
                // Not every value has its path in the list.
                val most = Long.MAX_VALUE.toULong()
                val sum = lost.fold(0uL) { sum, values -> sum + values.count().coerceAtMost(most - sum) }
                LostCount.Values(sum.toLong())
            }
        }

    private fun ExportedSection.toLibrary(): AndroidSection =
        when (this) {
            ExportedSection.Language -> AndroidSection.LANGUAGE
            ExportedSection.Layouts -> AndroidSection.LAYOUTS
            ExportedSection.Keybindings -> AndroidSection.KEYBINDINGS
            ExportedSection.EasyControls -> AndroidSection.EASY_CONTROLS
            ExportedSection.KeyRemote -> AndroidSection.KEY_REMOTE
        }

    /** The [chosen] sections that can be written, and the bytes [document] makes of them. */
    private fun written(
        values: SettingsValues,
        chosen: Set<ExportedSection>,
        svg: (String) -> ByteArray?,
        document: (List<SettingsSection>) -> ByteArray,
    ): WrittenDocument {
        val sections = mutableListOf<SettingsSection>()
        val kinds = mutableListOf<ExportedSection>()
        val repaired = mutableListOf<String>()
        val leftOut = mutableSetOf<String>()
        val refused = mutableListOf<RefusedSection>()
        for (kind in ExportedSection.entries.filter { it in chosen }) {
            val written = section(kind, values, svg)
            try {
                val sound = repairSection(written.section)
                checkSection(sound.section)
                sections += sound.section
                kinds += kind
                repaired += sound.changed
                leftOut += written.leftOut
            } catch (e: SectionFailure.Invalid) {
                refused += RefusedSection(kind, e.path, e.problem)
            }
        }
        return WrittenDocument(document(sections), repaired, leftOut, refused, kinds)
    }

    /** What the document in [input] has. No more of it is read than a document can be long. */
    @Throws(DocumentFailure::class, AppCheckException::class, IOException::class)
    fun read(input: InputStream): SettingsContents {
        val most = limits().documentBytes
        // One byte more shows that it is too long.
        val bytes = input.readAtMost(most.toInt() + 1)
        return SettingsDocument.parse(bytes).use { SettingsContents(it.header(), it.listSections(DocumentChecks)) }
    }

    private fun section(
        kind: ExportedSection,
        values: SettingsValues,
        svg: (String) -> ByteArray?,
    ): WrittenSection<SettingsSection> =
        when (kind) {
            ExportedSection.Language -> {
                WrittenSection(SettingsSection.Language(languageSection(values.language.stored)))
            }

            ExportedSection.Layouts -> {
                WrittenSection(SettingsSection.Layouts(values.layouts.active.toSection()))
            }

            ExportedSection.Keybindings -> {
                WrittenSection(SettingsSection.Keybindings(values.keys.toSection()))
            }

            ExportedSection.EasyControls -> {
                values.easy.toSection(svg).let { WrittenSection(SettingsSection.EasyControls(it.section), it.leftOut) }
            }

            ExportedSection.KeyRemote -> {
                values.pad.toSection(values.easy.icons, svg).let {
                    WrittenSection(SettingsSection.KeyRemote(it.section), it.leftOut)
                }
            }
        }

    /** The first [most] bytes, or all when there are fewer. */
    private fun InputStream.readAtMost(most: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        val part = ByteArray(DEFAULT_BUFFER_SIZE)
        while (bytes.size() < most) {
            val count = read(part, 0, minOf(part.size, most - bytes.size()))
            if (count < 0) break
            bytes.write(part, 0, count)
        }
        return bytes.toByteArray()
    }
}

/** The rules of an import that every Tasty app shares. */
interface ImportRules {
    /**
     * [received] with the app's default keys for each action it does not have. A default key that
     * [received] gives to another action is left out.
     */
    fun filled(received: KeybindingsSection): KeybindingsSection

    /** Which of [received] are not among [existing] yet. Layouts that differ only in their name are the same. */
    fun addition(
        received: LayoutsSection,
        existing: List<Layout>,
    ): LayoutAddition
}

/** The rules as the document library has them. */
object LibraryRules : ImportRules {
    override fun filled(received: KeybindingsSection): KeybindingsSection =
        KeybindingsSection(fillActions(received.actions, Keybindings.DEFAULT.toSection().actions, emptyList()))

    override fun addition(
        received: LayoutsSection,
        existing: List<Layout>,
    ): LayoutAddition = layoutAddition(received, existing.map { it.toDocument() })
}
