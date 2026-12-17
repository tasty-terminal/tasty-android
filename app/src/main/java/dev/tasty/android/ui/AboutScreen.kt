package dev.tasty.android.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.RowList
import io.github.tasty_terminal.tasty.R

/**
 * The About page: the app name and its version, then the way to the open source licenses. It covers
 * the area it is placed in; its back button and the system back close it.
 */
@Composable
fun AboutScreen(
    onOpenLicenses: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val version = remember(context) { versionName(context) }
    PageFrame(stringResource(R.string.about), onBack = onClose, modifier = modifier) {
        RowList {
            // Read only: it opens nothing.
            item {
                ListRow(
                    name = stringResource(R.string.app_name),
                    detail = stringResource(R.string.about_version, version),
                )
            }
            item {
                ListRow(
                    name = stringResource(R.string.open_source_licenses),
                    chevron = true,
                    rule = true,
                    onClick = onOpenLicenses,
                )
            }
        }
    }
}

/** The app's versionName from the package manager. */
private fun versionName(context: Context): String {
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
