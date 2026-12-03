package dev.tasty.android.settings

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The app language against the device's: following it, choosing one over it, and a value that is
 * none of the choices. Each case sets the device's languages and puts them back to English after.
 */
@RunWith(AndroidJUnit4::class)
class LanguageFollowTest {
    private val device = LanguageDevice

    @Before
    fun setUp() {
        device.reset()
        device.setDeviceLanguages(ENGLISH)
    }

    @After
    fun tearDown() {
        device.reset()
        device.setDeviceLanguages(ENGLISH)
        device.launch()
    }

    private fun record(what: String) {
        val activity = device.activity()
        device.log(
            TAG,
            "$what device=${device.deviceLanguages()} screen=${device.screen()} " +
                "application=${AppLanguage.onScreen(device.context.applicationContext).tag} " +
                "config=${activity.resources.configuration.locales.toLanguageTags()} " +
                "current=${LanguageSetting.of(activity).current()}",
        )
    }

    @Test
    fun aFreshInstallFollowsTheDevice() {
        device.launch()
        assertEquals(AppLanguage.Device, LanguageSetting.of(device.context).current())
        val cases =
            listOf(
                "ja-JP" to "ja",
                "ko-KR" to "ko",
                "zh-CN" to "zh-Hans",
                "zh-Hans-SG" to "zh-Hans",
                "zh-TW" to "en",
                "fr-FR" to "en",
                ENGLISH to "en",
            )
        for ((tags, screen) in cases) {
            device.setDeviceLanguages(tags)
            device.awaitScreen(screen)
            record("follow")
            assertEquals(AppLanguage.Device, LanguageSetting.of(device.activity()).current())
        }
        // Two device languages, the first none of the app's: what the screen shows is recorded.
        device.setDeviceLanguages("fr-FR,ja-JP")
        record("follow-two")
    }

    @Test
    fun aChosenLanguageDoesNotFollowTheDevice() {
        device.setDeviceLanguages("ja-JP")
        device.launch()
        device.awaitScreen("ja")
        device.choose(AppLanguage.Listed.English)
        device.awaitScreen("en")
        record("chosen")
        assertEquals(AppLanguage.Listed.English, LanguageSetting.of(device.activity()).current())

        device.setDeviceLanguages("ko-KR")
        device.awaitScreen("en")
        record("chosen-device-ko")

        device.choose(AppLanguage.Device)
        device.awaitScreen("ko")
        record("back-to-device")
        assertEquals(AppLanguage.Device, LanguageSetting.of(device.activity()).current())
    }

    @Test
    fun eachChoiceAppliesAtOnceAndTheSameChoiceDoesNothing() {
        device.launch()
        for (language in AppLanguage.Listed.entries.reversed() + AppLanguage.Device) {
            val asked = device.choose(language)
            assertEquals(Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU, asked)
            device.awaitScreen((language as? AppLanguage.Listed)?.tag ?: "en")
            assertEquals(language, LanguageSetting.of(device.activity()).current())
            record("choose")

            val before = device.activity()
            val (again, made) = device.counting { device.choose(language) }
            assertFalse(again)
            assertEquals(0, made)
            assertSame(before, device.activity())
        }
    }

    @Test
    fun aValueOutsideTheChoicesIsShownAndKept() {
        device.launch()
        val cases = listOf("fr-FR" to "en", "zh-CN" to "zh-Hans", "zh-TW" to "en", "fr-FR,ja-JP" to null)
        for ((value, screen) in cases) {
            val system = device.system
            if (system == null) device.store.write(value) else system.write(value)
            device.launch()
            if (screen != null) device.awaitScreen(screen)
            record("outside '$value'")
            val setting = LanguageSetting.of(device.activity())
            assertEquals(AppLanguage.NotFound(value), setting.current())

            val before = device.activity()
            val (again, made) = device.counting { device.choose(AppLanguage.NotFound(value)) }
            assertFalse(again)
            assertEquals(0, made)
            assertSame(before, device.activity())
            assertEquals(value, system?.read() ?: device.store.read())
            device.reset()
        }
    }

    private companion object {
        const val TAG = "LanguageFollow"
        const val ENGLISH = "en-US"
    }
}
