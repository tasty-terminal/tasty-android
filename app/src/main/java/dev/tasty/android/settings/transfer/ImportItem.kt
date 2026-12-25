package dev.tasty.android.settings.transfer

import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.QuickEntry

/**
 * What the pages of an import show of one [section], and so what applying it is held against: two
 * that are equal say the same to the user. Nothing in it is made anew each time, such as the file
 * name of an icon or the id of a layout.
 */
data class ImportItem(
    val section: ExportedSection,
    /** How many changes it makes; see [ImportPlan.changes]. */
    val count: Int,
    /** How many settings change to their default because the section does not have them. */
    val reset: Int,
    /** How many actions the section does not have lose default keys, because others in it use them. */
    val defaultTaken: Int,
    /** How many of its values are dropped, because the app cannot use them. */
    val dropped: Int,
    val changes: SectionChanges,
    /** Whether edits of keys that are not saved would be lost with it. */
    val draft: Boolean = false,
)

/** What a section changes: the settings now, and the ones to come. */
sealed interface SectionChanges {
    /** [unknown] is the received code when the app does not have that language. */
    data class Language(
        val now: AppLanguage,
        val next: AppLanguage,
        val unknown: String?,
    ) : SectionChanges

    /** The layouts that are [added], and how many are left out because the same one is there. */
    data class Layouts(
        val added: List<AddedLayout>,
        val skipped: Int,
    ) : SectionChanges

    /** The actions that get other keys. */
    data class Keys(
        val changed: List<KeyChange>,
    ) : SectionChanges

    /** The buttons as a whole. In place of its file name an icon has what it draws. */
    data class Buttons(
        val now: List<QuickEntry>,
        val next: List<QuickEntry>,
    ) : SectionChanges

    /** The key remote as a whole, with icons as in [Buttons]. */
    data class Pad(
        val now: FloatingKeys,
        val next: FloatingKeys,
    ) : SectionChanges
}

data class AddedLayout(
    val name: String,
    val setup: LayoutSetup,
)

data class KeyChange(
    val action: AppAction,
    val now: List<KeyChord>,
    val next: List<KeyChord>,
)
