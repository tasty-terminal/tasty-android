package dev.tasty.android.settings.transfer

import android.content.Context
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.ExportedSection
import uniffi.tasty_account.AppCheckException
import uniffi.tasty_account.DocumentFailure
import uniffi.tasty_account.SaveInfo
import uniffi.tasty_account.WriteFailure

/**
 * A [document], or the [problem] there was. [sizes] tells how large each section is when they were
 * too large together.
 */
class Made(
    val document: MadeDocument?,
    val problem: ExportProblem? = null,
    val sizes: Map<ExportedSection, Long> = emptyMap(),
)

/**
 * Makes documents of the settings as they are now, wherever they go then. The calls block; call them
 * off the main thread.
 */
class DocumentMaker internal constructor(
    private val settings: AppSettings,
    private val imports: SettingsImport,
) {
    /**
     * A document with the [chosen] sections. With [over], the bytes of another document, they take
     * the place of the same sections there and all else in it stays as it is written.
     */
    fun make(
        info: SaveInfo,
        chosen: Set<ExportedSection>,
        over: ByteArray? = null,
    ): Made =
        // No icon file goes while it is read.
        settings.locked {
            try {
                val values = imports.values()
                val written =
                    if (over == null) {
                        SettingsDocuments.write(info, values, chosen, settings::iconBytes)
                    } else {
                        SettingsDocuments.overwrite(info, values, chosen, settings::iconBytes, over)
                    }
                if (written.refused.size == chosen.size) {
                    Made(null, ExportProblem.NothingLeft)
                } else {
                    Made(MadeDocument(written.bytes, written.left(), written.written))
                }
            } catch (e: WriteFailure.TooLarge) {
                Made(null, ExportProblem.TooLarge(e.size.toLong()), sizes(info))
            } catch (e: WriteFailure) {
                Made(null, ExportProblem.NotMade(e.toString()))
            } catch (e: Exception) {
                Made(null, ExportProblem.NotMade(e.localizedMessage))
            }
        }

    /** What the document [before] loses when the [written] sections take the place of its own. */
    @Throws(DocumentFailure::class, AppCheckException::class)
    fun losses(
        before: ByteArray,
        written: List<ExportedSection>,
    ): SaveLosses = SettingsDocuments.losses(before, written)

    private fun WrittenDocument.left() =
        LeftOut(
            refused = refused.map { it.section },
            icons = leftOut.size,
            repaired = ExportedSection.entries.filter { kind -> repaired.any { it.substringBefore('.') == kind.id } },
        )

    /** How large a document with only one section is, for each of them. */
    private fun sizes(info: SaveInfo): Map<ExportedSection, Long> {
        val values = imports.values()
        return ExportedSection.entries.associateWith { section ->
            try {
                SettingsDocuments
                    .write(info, values, setOf(section), settings::iconBytes)
                    .bytes.size
                    .toLong()
            } catch (e: WriteFailure.TooLarge) {
                e.size.toLong()
            }
        }
    }

    companion object {
        /** One for the settings of the app. It keeps nothing, so there can be more than one. */
        fun of(context: Context): DocumentMaker = DocumentMaker(AppSettings.of(context), SettingsImport.of(context))
    }
}
