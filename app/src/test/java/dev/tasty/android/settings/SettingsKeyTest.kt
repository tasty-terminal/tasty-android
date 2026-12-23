package dev.tasty.android.settings

import org.junit.Assert.assertEquals
import org.junit.Test

/** Which stored values leave the app, and that a stored value keeps its name. */
class SettingsKeyTest {
    @Test
    fun everySectionButTheLanguageIsOneStoredValue() {
        val sections = SettingsKey.entries.mapNotNull { (it.use as? KeyUse.Exported)?.section }
        assertEquals(ExportedSection.entries - ExportedSection.Language, sections.sorted())
    }

    @Test
    fun theStoredNamesStay() {
        assertEquals(
            listOf(
                "keybindings",
                "easy_controls",
                "floating_keys",
                "layouts",
                "screen_sizes",
                "floating_keys_place",
                "import_pending",
            ),
            SettingsKey.entries.map { it.id },
        )
    }

    @Test
    fun whatStaysOnTheDeviceSaysWhy() {
        val kept = SettingsKey.entries.filter { it.use is KeyUse.Kept }
        assertEquals(
            listOf(SettingsKey.ScreenSizes, SettingsKey.OldPadPlace, SettingsKey.ImportPending),
            kept,
        )
    }
}
