package dev.tasty.android.ui

import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import java.io.File

/**
 * Saves screenshots of the device's screen in the screenshot folder under the app's external
 * files ([DIR]), for the review of the screens.
 */
internal object ScreenShots {
    private const val TAG = "ScreenShots"

    /** The screenshot folder under the app's external files. */
    const val DIR = "l2a-shots"
    private const val SETTLE_MS = 700L

    /** Saves the screen as it is once the app is idle, or does not come to rest, as `api<level>-<name>.png`. */
    fun shot(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.awaitIdle()
        Thread.sleep(SETTLE_MS)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        val dir = File(checkNotNull(instrumentation.targetContext.getExternalFilesDir(null)), DIR)
        dir.mkdirs()
        val file = File(dir, "api${Build.VERSION.SDK_INT}-$name.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        Log.i(TAG, "shot ${file.name} ${bitmap.width}x${bitmap.height}")
        assertTrue(file.length() > 0)
    }
}
