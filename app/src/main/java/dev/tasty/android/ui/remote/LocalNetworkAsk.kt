package dev.tasty.android.ui.remote

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.edit
import dev.tasty.android.net.AndroidLocalNetworkPermission
import dev.tasty.android.net.LocalNetworkPermission

/**
 * The local network permission as a failure screen needs it: which button to offer ([action]) and
 * what the buttons do ([request], [openSettings]). The activity makes it; [launch] shows the
 * system request.
 *
 * Whether the system may still ask is read from `shouldShowRequestPermissionRationale` and a flag
 * the app keeps of having asked once: before the first request the system says no rationale, as
 * it does once the user refused for good, and the flag tells the two apart. The flag is set when a
 * request starts, also one the gate starts ([markAsked]). A request the user closed without an
 * answer may count as asked; the settings button then still leads to the permission.
 */
class LocalNetworkAsk(
    private val activity: Activity,
    private val permission: LocalNetworkPermission,
    private val launch: () -> Unit,
) {
    /** The button a local network failure offers now ([localNetworkAction]). */
    fun action(): FeedbackAction =
        localNetworkAction(
            granted = !permission.required() || permission.granted(),
            canAskAgain =
                !asked(activity) ||
                    activity.shouldShowRequestPermissionRationale(AndroidLocalNetworkPermission.NAME),
        )

    /** Shows the system request; its answer only updates the permission state. */
    fun request() {
        markAsked(activity)
        launch()
    }

    /** Opens the app's page in the system settings, where the permission is given. */
    fun openSettings() {
        val intent =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null))
        activity.startActivity(intent)
    }

    companion object {
        private const val PREFERENCES = "local_network"
        private const val ASKED = "asked"

        /** Notes that the app asked for the permission once. */
        fun markAsked(context: Context) {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit { putBoolean(ASKED, true) }
        }

        private fun asked(context: Context): Boolean =
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(ASKED, false)
    }
}
