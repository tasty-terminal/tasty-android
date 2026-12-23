package dev.tasty.android.settings.transfer

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.Keybindings
import dev.tasty.android.settings.Layouts
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_account.AndroidUse
import uniffi.tasty_account.SaveInfo
import uniffi.tasty_account.SettingsDocument
import uniffi.tasty_account.actions
import uniffi.tasty_account.keyTokenText
import uniffi.tasty_account.limits

/** The settings document library in the app's own library, and that it and the app agree. */
@RunWith(AndroidJUnit4::class)
class DocumentLibraryTest {
    @Test
    fun anEmptyDocumentReadsBack() {
        val info = SaveInfo(appVersion = "0.0.0-test", unixSeconds = 0uL, deviceName = "Tasty test", slotName = null)
        val bytes = SettingsDocument.create(info, emptyList()).use { it.bytes() }
        SettingsDocument.parse(bytes).use { read ->
            assertEquals("1970-01-01T00:00:00Z", read.header().createdAt)
            assertEquals("Tasty test", read.header().deviceName)
            assertNull(read.provenance("language"))
            assertArrayEquals(bytes, read.bytes())
        }
    }

    @Test
    fun theLimitsAreTheOnesOfTheApp() {
        val limits = limits()
        assertEquals(EasyControls.MAX_BUTTONS.toULong(), limits.easyControlButtons)
        assertEquals(EasyControls.MAX_LEVEL.toULong(), limits.easyControlDepth)
        assertEquals(Layouts.MAX_ACTIVE.toULong(), limits.layouts)
    }

    @Test
    fun theActionsAndTheirDefaultKeysAreTheOnesOfTheApp() {
        val ofAndroid = actions().filter { it.android != AndroidUse.NO }
        assertEquals(AppAction.entries.map { it.id }.toSet(), ofAndroid.map { it.name }.toSet())
        val withKeys = ofAndroid.filter { it.android == AndroidUse.KEYS }
        assertEquals(
            AppAction.BINDABLE.associate { action -> action.id to Keybindings.DEFAULT[action].map { it.token } },
            withKeys.associate { action -> action.name to action.androidKeys.map(::keyTokenText) },
        )
    }
}
