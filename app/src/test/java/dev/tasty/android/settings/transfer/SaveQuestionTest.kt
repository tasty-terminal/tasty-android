package dev.tasty.android.settings.transfer

import dev.tasty.android.settings.ExportedSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uniffi.tasty_account.Platform

/** What the user is asked before settings take the place of others. */
class SaveQuestionTest {
    private val all = ExportedSection.entries.toList()
    private val names = all.map { it.id }
    private val lines =
        listOf(
            LostLine(ExportedSection.Language, Platform.LINUX, LostCount.None),
            LostLine(ExportedSection.Keybindings, Platform.MACOS, LostCount.Values(3)),
            LostLine(ExportedSection.Layouts, Platform.WINDOWS, LostCount.Unknown),
        )

    private fun document(
        lines: List<LostLine> = emptyList(),
        sections: List<String> = names,
    ) = SavedBefore.Document(SaveLosses(lines, sections))

    private fun parts(vararg names: String) = SaveQuestion(false, emptyList(), names.toList())

    @Test
    fun whereNothingIsNothingIsAsked() {
        for (written in listOf(all, all.take(1), emptyList())) {
            assertNull(saveQuestion(SavedBefore.Nothing, written, keeps = true))
            assertNull(saveQuestion(SavedBefore.Nothing, written, keeps = false))
        }
    }

    @Test
    fun whatCannotBeReadIsAlwaysAskedAbout() {
        val unseen = SaveQuestion(true, emptyList(), emptyList())
        for (written in listOf(all, all.take(1), emptyList())) {
            assertEquals(unseen, saveQuestion(SavedBefore.Unreadable, written, keeps = true))
            assertEquals(unseen, saveQuestion(SavedBefore.Unreadable, written, keeps = false))
        }
    }

    @Test
    fun anOverwriteAsksOnlyAboutTheSectionsItReplaces() {
        val before = document(lines, names + "theme")
        assertEquals(SaveQuestion(false, lines, emptyList()), saveQuestion(before, all, keeps = true))
        assertNull(saveQuestion(document(sections = names + "theme"), all.take(1), keeps = true))
    }

    @Test
    fun aNewDocumentAlsoNamesWhatIsNotInIt() {
        val before = document(lines, names + "theme")
        assertEquals(SaveQuestion(false, lines, listOf("theme")), saveQuestion(before, all, keeps = false))
        assertEquals(SaveQuestion(false, lines, emptyList()), saveQuestion(document(lines), all, keeps = false))
        assertNull(saveQuestion(document(), all, keeps = false))
    }

    @Test
    fun aSectionTheAppDoesNotKnowIsNamedThoughAllArePicked() {
        val before = document(sections = listOf("theme") + names + "clouds")
        assertEquals(parts("theme", "clouds"), saveQuestion(before, all, keeps = false))
    }

    /** Whether it was not picked or could not be written, it is not among the written ones. */
    @Test
    fun aSectionThatWasNotWrittenIsNamed() {
        val written = all - ExportedSection.EasyControls - ExportedSection.Language
        assertEquals(parts("language", "easy_controls"), saveQuestion(document(), written, keeps = false))
    }

    @Test
    fun aSectionThatIsNotThereIsNotNamed() {
        val before = document(sections = listOf("language"))
        assertNull(saveQuestion(before, listOf(ExportedSection.Language), keeps = false))
        assertEquals(parts("language"), saveQuestion(before, listOf(ExportedSection.Layouts), keeps = false))
    }
}
