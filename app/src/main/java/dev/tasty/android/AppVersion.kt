package dev.tasty.android

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/** The app's versionName from the package manager. */
internal fun appVersion(context: Context): String {
    val manager = context.packageManager
    val info =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            manager.getPackageInfo(context.packageName, 0)
        }
    return info.versionName.orEmpty()
}
