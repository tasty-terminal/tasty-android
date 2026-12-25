package dev.tasty.android.settings

import android.app.Activity
import android.app.Application
import android.app.LocaleManager
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.tasty.android.MainActivity
import dev.tasty.android.ui.awaitIdle
import java.util.concurrent.atomic.AtomicInteger

/** The device and the app's stored language, as the language tests set and read them. */
internal object LanguageDevice {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context: Context = instrumentation.targetContext

    val store get() = PreferencesLanguageStore(context)

    /** The system's per-app language; null before Android 13. */
    val system: SystemLanguage?
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) LocaleManagerLanguage(context) else null

    /** The value set aside as not movable; null when there is none. */
    val setAside: String?
        get() =
            context
                .getSharedPreferences(PreferencesLanguageStore.FILE, Context.MODE_PRIVATE)
                .getString(PreferencesLanguageStore.KEY_UNMIGRATED, null)

    /** Back to a fresh install: nothing stored, nothing set aside, the system following the device. */
    fun reset() {
        context
            .getSharedPreferences(PreferencesLanguageStore.FILE, Context.MODE_PRIVATE)
            .edit(commit = true) { clear() }
        system?.let { if (it.read().isNotEmpty()) it.write("") }
    }

    /**
     * Stores [value] on disk at once, as the app's own store would; null removes it. The run of the
     * instrumentation ends its process right after, before a store that writes later has written.
     */
    fun storeNow(value: String?) {
        context
            .getSharedPreferences(PreferencesLanguageStore.FILE, Context.MODE_PRIVATE)
            .edit(commit = true) {
                val key = PreferencesLanguageStore.KEY
                if (value == null) remove(key) else putString(key, value)
            }
    }

    /**
     * The device's own languages, whatever the app's language is. From Android 13 on the process's
     * configuration carries the app's languages, so the system is asked instead.
     */
    fun deviceLanguages(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(LocaleManager::class.java).systemLocales.toLanguageTags()
        } else {
            Resources
                .getSystem()
                .configuration.locales
                .toLanguageTags()
        }

    /**
     * Sets the device's languages as the system's language settings do. The call is the platform's
     * own, not part of the SDK; it needs the shell's permission and a device that lets tests reach it.
     */
    fun setDeviceLanguages(tags: String) {
        if (deviceLanguages() == tags) return
        val automation = instrumentation.uiAutomation
        automation.adoptShellPermissionIdentity()
        try {
            Class
                .forName("com.android.internal.app.LocalePicker")
                .getMethod("updateLocales", LocaleList::class.java)
                .invoke(null, LocaleList.forLanguageTags(tags))
        } finally {
            automation.dropShellPermissionIdentity()
        }
        await("the device languages $tags") { deviceLanguages() == tags }
        settle()
    }

    /** Starts the app's activity anew and gives it once it is on screen. */
    fun launch(): MainActivity {
        val intent =
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        instrumentation.startActivitySync(intent)
        settle()
        return activity()
    }

    /** The activity on screen now, after any making again has finished. */
    fun activity(): MainActivity {
        var found: MainActivity? = null
        await("an activity on screen") {
            instrumentation.awaitIdle()
            instrumentation.runOnMainSync {
                found =
                    ActivityLifecycleMonitorRegistry
                        .getInstance()
                        .getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>()
                        .firstOrNull()
            }
            found != null
        }
        return checkNotNull(found)
    }

    /** The tag of the language the activity on screen is in. */
    fun screen(): String = AppLanguage.onScreen(activity()).tag

    /** Waits until the activity on screen is in the language [tag]. */
    fun awaitScreen(tag: String) {
        await("the screen in $tag") { screen() == tag }
    }

    /**
     * Chooses [choice] the way the settings page does: the activity is made again when the choice
     * asks for it. True when the choice asked for it.
     */
    fun choose(choice: AppLanguage): Boolean {
        val activity = activity()
        var again = false
        instrumentation.runOnMainSync {
            again = LanguageSetting.of(activity).choose(choice)
            if (again) activity.recreate()
        }
        settle()
        return again
    }

    /** Lets a change the system started reach the screen. */
    fun settle() {
        instrumentation.awaitIdle()
        SystemClock.sleep(1500)
        instrumentation.awaitIdle()
    }

    /** Counts the activities made while [block] runs. */
    fun <T> counting(block: () -> T): Pair<T, Int> {
        val made = AtomicInteger()
        val application = context.applicationContext as Application
        val callbacks =
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(
                    activity: Activity,
                    state: Bundle?,
                ) {
                    made.incrementAndGet()
                }

                override fun onActivityStarted(activity: Activity) = Unit

                override fun onActivityResumed(activity: Activity) = Unit

                override fun onActivityPaused(activity: Activity) = Unit

                override fun onActivityStopped(activity: Activity) = Unit

                override fun onActivitySaveInstanceState(
                    activity: Activity,
                    state: Bundle,
                ) = Unit

                override fun onActivityDestroyed(activity: Activity) = Unit
            }
        application.registerActivityLifecycleCallbacks(callbacks)
        try {
            return block() to made.get()
        } finally {
            application.unregisterActivityLifecycleCallbacks(callbacks)
        }
    }

    /** Writes a line the test runs leave for the report. */
    fun log(
        tag: String,
        line: String,
    ) {
        Log.i(tag, "sdk=${Build.VERSION.SDK_INT} $line")
    }

    /** Waits until [condition] holds, and fails with [what] when it does not within [seconds]. */
    fun await(
        what: String,
        seconds: Int = 15,
        condition: () -> Boolean,
    ) {
        val until = SystemClock.uptimeMillis() + seconds * 1000L
        while (SystemClock.uptimeMillis() < until) {
            if (condition()) return
            SystemClock.sleep(100)
        }
        throw AssertionError("timed out waiting for $what")
    }
}
