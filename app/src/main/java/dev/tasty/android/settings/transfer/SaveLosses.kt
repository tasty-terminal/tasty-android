package dev.tasty.android.settings.transfer

import dev.tasty.android.settings.ExportedSection
import uniffi.tasty_account.Platform

/** How many values of a section would be gone. */
sealed interface LostCount {
    /** The section cannot be read here, so nothing can be counted. */
    data object Unknown : LostCount

    data object None : LostCount

    data class Values(
        val count: Long,
    ) : LostCount
}

/** A [section] that another platform wrote and that a save replaces, with what goes with it. */
data class LostLine(
    val section: ExportedSection,
    val writtenBy: Platform,
    val count: LostCount,
)

/**
 * What a save would take from the document that is there: a line for each replaced section that
 * another platform wrote. [sections] has the names of all sections of that document, also those
 * this app does not know.
 */
data class SaveLosses(
    val lines: List<LostLine>,
    val sections: List<String>,
)

/** What is there now, where a document is to be saved. */
sealed interface SavedBefore {
    data object Nothing : SavedBefore

    /** Something this app cannot read, damaged or from a newer one. */
    data object Unreadable : SavedBefore

    class Document(
        val losses: SaveLosses,
    ) : SavedBefore
}

/**
 * What the user is asked before a save. [unseen] says that nobody can tell what is replaced, [lines]
 * what goes with the replaced sections, and [parts] names the sections that would be gone as a whole.
 */
data class SaveQuestion(
    val unseen: Boolean,
    val lines: List<LostLine>,
    val parts: List<String>,
)

/**
 * The question before a document with the [written] sections takes the place of [before], or null
 * when there is nothing to ask. With [keeps] the other sections of the document that is there stay;
 * without it they go too, so those that are not [written] are named. What cannot be read is always
 * asked about.
 */
fun saveQuestion(
    before: SavedBefore,
    written: List<ExportedSection>,
    keeps: Boolean,
): SaveQuestion? =
    when (before) {
        is SavedBefore.Nothing -> {
            null
        }

        is SavedBefore.Unreadable -> {
            SaveQuestion(unseen = true, lines = emptyList(), parts = emptyList())
        }

        is SavedBefore.Document -> {
            val names = written.map { it.id }.toSet()
            val parts = if (keeps) emptyList() else before.losses.sections.filter { it !in names }
            SaveQuestion(unseen = false, lines = before.losses.lines, parts = parts)
                .takeIf { it.lines.isNotEmpty() || it.parts.isNotEmpty() }
        }
    }
