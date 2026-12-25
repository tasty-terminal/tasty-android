package dev.tasty.android.ui

import android.os.Handler
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.settings.LanguageDevice
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

/** A picture of a screen that never comes to rest is still taken. */
@RunWith(AndroidJUnit4::class)
class IdleTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var busy = false

    /** Has a next message due whenever one is done, as an animation has on a slow device. */
    private val again =
        object : Runnable {
            override fun run() {
                if (busy) main.post(this)
            }
        }

    @After
    fun rest() {
        busy = false
        LanguageDevice.reset()
    }

    @Test(timeout = LIMIT_MS)
    fun aScreenThatNeverRestsIsStillFoundAndPictured() {
        LanguageDevice.launch()
        busy = true
        main.post(again)
        assertFalse(instrumentation.awaitIdle())
        LanguageDevice.activity()
        ScreenShots.shot("never-at-rest")
    }

    private companion object {
        const val LIMIT_MS = 60_000L
    }
}
