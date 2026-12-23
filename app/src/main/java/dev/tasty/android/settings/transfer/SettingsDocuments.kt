package dev.tasty.android.settings.transfer

import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.Keybindings
import dev.tasty.android.settings.Layout
import dev.tasty.android.settings.Layouts
import uniffi.tasty_account.AppCheckException
import uniffi.tasty_account.DocumentFailure
import uniffi.tasty_account.DocumentHeader
import uniffi.tasty_account.KeybindingsSection
import uniffi.tasty_account.LayoutAddition
import uniffi.tasty_account.LayoutsSection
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
 * and changed in the document, [leftOut] the files of the user's icons that are not in it, and
 * [refused] the sections that are not in it.
 */
class WrittenDocument(
    val bytes: ByteArray,
    val repaired: List<String>,
    val leftOut: Set<String>,
    val refused: List<RefusedSection>,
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
    ): WrittenDocument {
        val sections = mutableListOf<SettingsSection>()
        val repaired = mutableListOf<String>()
        val leftOut = mutableSetOf<String>()
        val refused = mutableListOf<RefusedSection>()
        for (kind in ExportedSection.entries.filter { it in chosen }) {
            val written = section(kind, values, svg)
            try {
                val sound = repairSection(written.section)
                checkSection(sound.section)
                sections += sound.section
                repaired += sound.changed
                leftOut += written.leftOut
            } catch (e: SectionFailure.Invalid) {
                refused += RefusedSection(kind, e.path, e.problem)
            }
        }
        val bytes = SettingsDocument.create(info, sections).use { it.bytes() }
        return WrittenDocument(bytes, repaired, leftOut, refused)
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
