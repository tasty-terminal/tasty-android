package dev.tasty.android.settings

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * From Android 13 on, a language the app stored itself that has not moved to the system yet: it
 * does not move again in the same process, and a choice in the app ends its wait.
 */
@RunWith(AndroidJUnit4::class)
class LanguageWaitTest {
    private val device = LanguageDevice

    @Before
    fun setUp() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        device.reset()
        // The first activity of this process has moved what there was, so the next ones do not.
        device.launch()
    }

    @After
    fun tearDown() {
        device.reset()
    }

    private fun record(what: String) {
        device.log(
            TAG,
            "$what system='${device.system?.read()}' stored=${device.store.read()} screen=${device.screen()}",
        )
    }

    @Test
    fun anActivityMadeAgainDoesNotMoveTheValue() {
        device.store.write("ja")
        val activity = device.activity()
        val (_, made) =
            device.counting {
                InstrumentationRegistry.getInstrumentation().runOnMainSync { activity.recreate() }
                device.settle()
            }
        record("made-again made=$made")
        assertEquals(1, made)
        assertEquals("ja", device.store.read())
        assertEquals("", checkNotNull(device.system).read())
    }

    @Test
    fun aNewChoiceWhileWaitingIsWrittenAndEndsTheWait() {
        device.store.write("ja")
        device.choose(AppLanguage.Listed.Korean)
        device.awaitScreen("ko")
        record("new-choice")
        assertEquals("ko", checkNotNull(device.system).read())
        assertNull(device.store.read())
    }

    @Test
    fun theSameChoiceWhileWaitingOnlyEndsTheWait() {
        device.store.write("ja")
        val before = device.activity()
        val (_, made) = device.counting { device.choose(AppLanguage.Device) }
        record("same-choice made=$made")
        assertEquals(0, made)
        assertSame(before, device.activity())
        assertEquals("", checkNotNull(device.system).read())
        assertNull(device.store.read())
    }

    private companion object {
        const val TAG = "LanguageWait"
    }
}
