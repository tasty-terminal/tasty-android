package dev.tasty.android.hub

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.annotation.VisibleForTesting

/**
 * Gets the address that ends a sign-in in the browser. It shows nothing: it hands the address to
 * [HubAccount], brings the window to the front that the sign-in was started in, and closes. The
 * address is never logged, and any app can send one.
 *
 * The filter is not on the main activity because each address would make another one of it.
 */
internal class HubReturnActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val answer = HubAccount.of(this).callback(intent.dataString, HubProcess.alone)
        intent.data = null
        if (answer.toFront) bringAppToFront(answer.taskId)
        if (isTaskRoot) finishAndRemoveTask() else finish()
    }

    private fun bringAppToFront(wanted: Int?) {
        val tasks = getSystemService(ActivityManager::class.java).appTasks.associateBy(::id)
        val moved =
            when (val pick = pickWindow(tasks.keys.filterNotNull(), taskId, wanted)) {
                is WindowPick.MoveTo -> tasks[pick.taskId]?.let(::moveToFront) == true
                WindowPick.Launch -> false
            }
        if (!moved) {
            packageManager.getLaunchIntentForPackage(packageName)?.let {
                startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    /** Null when the task was removed meanwhile. */
    private fun id(task: ActivityManager.AppTask): Int? =
        try {
            task.taskInfo?.taskId
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun moveToFront(task: ActivityManager.AppTask): Boolean =
        try {
            task.moveToFront()
            true
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "the window is gone: ${e.javaClass.simpleName}")
            false
        }

    private companion object {
        const val TAG = "HubReturn"
    }
}

/** Whether this process has had a window. */
internal object HubProcess {
    /**
     * Whether no activity but [HubReturnActivity] was made in this process yet: the process was
     * started for the address it got. Only on the main thread.
     */
    var alone = true
        @VisibleForTesting set

    /** Begins to look. Before the first activity of the process. */
    fun watch(app: Application) = app.registerActivityLifecycleCallbacks(Watch)

    private object Watch : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(
            activity: Activity,
            savedInstanceState: Bundle?,
        ) {
            if (activity !is HubReturnActivity) alone = false
        }

        override fun onActivityStarted(activity: Activity) = Unit

        override fun onActivityResumed(activity: Activity) = Unit

        override fun onActivityPaused(activity: Activity) = Unit

        override fun onActivityStopped(activity: Activity) = Unit

        override fun onActivitySaveInstanceState(
            activity: Activity,
            outState: Bundle,
        ) = Unit

        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
