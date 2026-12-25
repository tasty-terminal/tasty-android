package dev.tasty.android.ui.settings

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tasty.android.MainActivity
import dev.tasty.android.settings.transfer.ImportEnd
import dev.tasty.android.settings.transfer.SettingsTransfer
import dev.tasty.android.workspace.OnDevice
import org.junit.Test
import org.junit.runner.RunWith

/** The app's screen is made again when an import changed the language the app keeps itself. */
@RunWith(AndroidJUnit4::class)
class TransferRemakeTest : OnDevice("transfer-remake-late") {
    private fun ActivityScenario<MainActivity>.activity(): MainActivity {
        lateinit var activity: MainActivity
        onActivity { activity = it }
        return activity
    }

    @Test
    fun theActivityIsMadeAgainOnceForEachNewLanguage() {
        ActivityScenario.launch(MainActivity::class.java).use { app ->
            val first = app.activity()
            val transfer = SettingsTransfer.of(context)
            transfer.ended(ImportEnd(ImportEnd.How.None, remake = false), name = null)
            instrumentation.waitForIdleSync()
            check(app.activity() === first) { "made again for nothing" }
            transfer.ended(ImportEnd(ImportEnd.How.None, remake = true), name = null)
            waitUntil("the activity is made again") { app.activity() !== first }
            val second = app.activity()
            instrumentation.waitForIdleSync()
            check(app.activity() === second) { "made again twice" }
        }
    }
}
