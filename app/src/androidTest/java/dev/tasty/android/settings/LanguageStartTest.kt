package dev.tasty.android.settings

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What a start of the app does with the language that is stored. A language stored by the app
 * moves to the system once per process, at the first activity, so each case is two runs of the
 * instrumentation, each its own process: [seed] writes a state and [start] starts the app on it
 * and compares. The runner's arguments say what to write and what to expect:
 *
 *     -e class dev.tasty.android.settings.LanguageStartTest#seed -e stored ja -e system none
 *     -e class dev.tasty.android.settings.LanguageStartTest#start -e system ja -e stored none -e screen ja
 *
 * `none` is no value and `empty` the empty text. Without arguments both tests are skipped.
 */
@RunWith(AndroidJUnit4::class)
class LanguageStartTest {
    private val arguments = InstrumentationRegistry.getArguments()
    private val device = LanguageDevice

    private fun argument(name: String): String? =
        when (val value = arguments.getString(name)) {
            null, "none" -> null
            "empty" -> ""
            else -> value
        }

    /**
     * Writes the state the next start finds: `stored` and, from Android 13 on, `system`, or makes
     * the choice `choose` the way the settings page does. `keep true` starts from the state left
     * by the run before instead of a fresh install.
     */
    @Test
    fun seed() {
        assumeTrue(listOf("stored", "system", "choose").any { arguments.containsKey(it) })
        if (arguments.getString("keep") != "true") device.reset()
        if (arguments.containsKey("stored")) device.storeNow(argument("stored"))
        if (arguments.containsKey("system")) checkNotNull(device.system).write(argument("system").orEmpty())
        if (arguments.containsKey("choose")) {
            LanguageSetting.of(device.context).choose(AppLanguage.fromStored(argument("choose")))
            // What the choice stored reaches the disk before this process ends.
            device.storeNow(device.store.read())
        }
        device.log(TAG, "seed system='${device.system?.read()}' stored=${device.store.read()} aside=${device.setAside}")
    }

    /**
     * Starts the app and compares what it left: `system` (the system's list, `none` for empty),
     * `stored`, `aside`, and `screen`, the tag of the language the activity's words are in.
     */
    @Test
    fun start() {
        assumeTrue(arguments.containsKey("screen"))
        val screen = checkNotNull(argument("screen"))
        val (_, made) =
            device.counting {
                device.launch()
                device.awaitScreen(screen)
            }
        device.log(
            TAG,
            "start made=$made screen=${device.screen()} system='${device.system?.read()}' " +
                "stored=${device.store.read()} aside=${device.setAside} " +
                "current=${LanguageSetting.of(device.context).current()}",
        )
        if (arguments.containsKey("system")) {
            assertEquals(argument("system").orEmpty(), checkNotNull(device.system).read())
        }
        if (arguments.containsKey("stored")) assertEquals(argument("stored"), device.store.read())
        if (arguments.containsKey("aside")) assertEquals(argument("aside"), device.setAside)
    }

    private companion object {
        const val TAG = "LanguageStart"
    }
}
