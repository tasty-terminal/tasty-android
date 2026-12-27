package dev.tasty.android.settings.transfer

import dev.tasty.android.settings.ExportedSection
import uniffi.tasty_account.ReadSection
import uniffi.tasty_account.SectionProvenance

/** Work that is under way since [since], a time of the clock that made it. */
data class Work(
    val id: Long,
    val since: Long,
)

/** Everything about settings files that outlives a page: what is under way, what is open and how things ended. */
data class TransferState(
    /** The system asks the user for a file to import: what an earlier one has does not open meanwhile. */
    val picking: Boolean = false,
    /** The picked file that is being read. */
    val reading: Work? = null,
    /** The files that are being written. */
    val saving: List<Work> = emptyList(),
    /** An import the disk let end neither way. */
    val unfinished: UnfinishedImport? = null,
    /** How what went out ended, the newest first. */
    val exports: List<TransferResult> = emptyList(),
    /** How what came in ended, the newest first. */
    val imports: List<TransferResult> = emptyList(),
    /** The page that picks what goes to a file, while it is open. */
    val export: ExportForm? = null,
    /** The page of an import, while it is open. */
    val held: HeldImport? = null,
) {
    /** Whether something is waiting that needs the user, and that no one has seen yet. */
    val needsLook: Boolean
        get() = unfinished != null || (exports + imports).any { !it.seen && it.outcome.grave }
}

/** An import that is pending on the disk. [name] is its file, null when an earlier process began it. */
data class UnfinishedImport(
    val name: String?,
    /** The try to end it that is under way. */
    val trying: Work? = null,
)

/** One [outcome] that waits to be closed. It is [seen] once it was drawn on screen with the app in front. */
data class TransferResult(
    val id: Long,
    val outcome: TransferOutcome,
    val seen: Boolean = false,
)

/** How something with a settings file ended. */
sealed interface TransferOutcome {
    /** Nothing about it needs a look: the next result of its way takes its place. */
    val success: Boolean get() = false

    /** It is a warning or an error. */
    val grave: Boolean get() = false

    /** The file [name] was written; [left] is what is not in it as it is here. */
    data class Exported(
        val name: String,
        val left: LeftOut,
    ) : TransferOutcome {
        override val success get() = left == LeftOut.NONE
        override val grave get() = left.loses
    }

    /** The file [name] could not be written. [detail] is what the system said. */
    data class ExportFailed(
        val name: String,
        val detail: String?,
    ) : TransferOutcome {
        override val grave get() = true
    }

    data class Imported(
        val earlierCancelled: Boolean,
    ) : TransferOutcome {
        override val success get() = true
    }

    /** The picked file [name] could not be read. */
    data class NotRead(
        val name: String,
        val problem: ReadProblem,
    ) : TransferOutcome {
        override val grave get() = true
    }

    /** An import changed nothing. [name] is its file, null when an earlier process began it. */
    data class ImportFailed(
        val name: String?,
        val why: ImportFailure,
        val earlierCancelled: Boolean,
    ) : TransferOutcome {
        override val grave get() = true
    }

    /** An import from before was cancelled, and nothing else here says so. */
    data object EarlierCancelled : TransferOutcome
}

/** Why an import changed nothing. */
enum class ImportFailure {
    /** It began, and what it had done was undone. */
    Cancelled,

    /** It did not begin, as one from before had not ended. */
    NotStarted,

    /** The settings here were not the ones its list was made of any more. */
    SettingsChanged,
}

/** How a saved file differs from the settings here. */
data class LeftOut(
    /** The sections that are not in it. */
    val refused: List<ExportedSection>,
    /** How many icons are not in it. */
    val icons: Int,
    /** The sections with a value that was changed to fit. */
    val repaired: List<ExportedSection>,
) {
    /** Whether something is missing, and not only changed. */
    val loses: Boolean get() = refused.isNotEmpty() || icons > 0

    companion object {
        val NONE = LeftOut(emptyList(), 0, emptyList())
    }
}

/** Why a picked file cannot be imported. */
enum class ReadProblem { TooLarge, NotSettings, Newer, Damaged, Unreadable }

/** The page that picks what goes to a file. */
data class ExportForm(
    val chosen: Set<ExportedSection>,
    /** The document that is being made. */
    val making: Work? = null,
    /** The document to be saved, of the [chosen] sections. */
    val made: MadeDocument? = null,
    /** Whether the user is to be asked where [made] goes. */
    val asks: Boolean = false,
    val problem: ExportProblem? = null,
    /** How large each section is, in bytes, once they were too large together. */
    val sizes: Map<ExportedSection, Long> = emptyMap(),
)

/** A document, what of the settings is not in it as it is here, and the sections [written] to it. */
class MadeDocument(
    val bytes: ByteArray,
    val left: LeftOut,
    val written: List<ExportedSection>,
)

/** Why no document could be made. */
sealed interface ExportProblem {
    /** It would have [size] bytes, more than a document can. */
    data class TooLarge(
        val size: Long,
    ) : ExportProblem

    data class NotMade(
        val detail: String?,
    ) : ExportProblem

    /** None of the chosen sections can be in a document. */
    data object NothingLeft : ExportProblem
}

/** What a picked file has, and the page that shows it. */
data class HeldImport(
    val id: Long,
    /** The file's name. */
    val name: String,
    val received: List<ReadSection>,
    /** Where each section comes from. */
    val origins: Map<ExportedSection, SectionProvenance>,
    /** What each section changes. */
    val items: List<ImportItem>,
    val unread: List<UnreadSection>,
    /** The sections only other platforms use. */
    val unused: List<UnusedSection>,
    val chosen: Set<ExportedSection>,
    val note: ImportNote? = null,
    val applying: Work? = null,
    /** How many taps on Apply came back to this page, with a [note] or with other [items]. */
    val answers: Int = 0,
) {
    /** Whether there is something in it that changes the settings. */
    val changes: Boolean get() = items.any { it.count > 0 }
}

/** A section that cannot be imported, by the [name] in the document. */
data class UnreadSection(
    val name: String,
    val reason: UnreadReason,
)

enum class UnreadReason { Unknown, Newer, IconTooLarge, Invalid }

data class UnusedSection(
    val name: String,
    val origin: SectionProvenance,
)

/** What the page of an import says of the last tap on Apply. */
sealed interface ImportNote {
    /** Applying failed and nothing changed. */
    data class Failed(
        val earlierCancelled: Boolean,
    ) : ImportNote

    /** An import from before could not be ended, so this one did not begin. */
    data object EarlierPending : ImportNote

    /** Nothing was applied, as [changed] would do something else than the list showed. The list is a new one. */
    data class Updated(
        val changed: List<ExportedSection>,
        val earlierCancelled: Boolean,
    ) : ImportNote

    /** The new list changes nothing any more; an import from before was cancelled on the way. */
    data object EarlierCancelled : ImportNote
}

/** These results once the user began something new, having [seen] these when they tapped it. */
internal fun List<TransferResult>.afterStart(seen: Set<Long>): List<TransferResult> = filter { it.id !in seen }

/**
 * These results with [result], the newest. It takes the place of a success, never of anything else.
 * What an unseen success said of an import from before stays.
 */
internal fun List<TransferResult>.withNewest(result: TransferResult): List<TransferResult> =
    listOf(result) +
        mapNotNull { old ->
            val outcome = old.outcome
            when {
                !outcome.success -> {
                    old
                }

                !old.seen && outcome is TransferOutcome.Imported && outcome.earlierCancelled -> {
                    old.copy(outcome = TransferOutcome.EarlierCancelled)
                }

                else -> {
                    null
                }
            }
        }
