package dev.tasty.android.ui

import android.content.res.AssetManager
import androidx.annotation.WorkerThread
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.tasty.android.ui.parts.PageFrame
import dev.tasty.android.ui.parts.RowList
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.tasty.android.ui.TastyTokens as T

/**
 * The open source licenses page: the notice file that the build puts in the APK assets, shown as it
 * is in the mono face at body size, so its own columns and rules keep their shape. Each line of the
 * file is one item of the page's list, and a line wider than the page wraps: nothing scrolls
 * sideways. The text can be selected and copied. Its back button and the system back close it.
 */
@Composable
fun LicensesScreen(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val assets = LocalContext.current.assets
    val lines by produceState(emptyList<String>(), assets) {
        value = withContext(Dispatchers.IO) { Notice.read(assets) }
    }
    PageFrame(stringResource(R.string.open_source_licenses), onBack = onClose, modifier = modifier) {
        SelectionContainer {
            RowList {
                item { Spacer(Modifier.height(T.spaceMd)) }
                items(lines.size) { index ->
                    Text(
                        text = lines[index],
                        modifier = Modifier.fillMaxWidth().padding(horizontal = T.androidPopupPaddingX),
                        color = T.textPrimary,
                        fontSize = T.fontSizeBody,
                        fontFamily = T.fontMono,
                        softWrap = true,
                    )
                }
                item { Spacer(Modifier.height(T.spaceMd)) }
            }
        }
    }
}

/** The license notice asset (THIRD_PARTY_NOTICES.txt at the repo root, U10). */
object Notice {
    const val ASSET = "THIRD_PARTY_NOTICES.txt"

    /** Reads the asset as UTF-8 and splits it into lines. */
    @WorkerThread
    fun read(assets: AssetManager): List<String> =
        assets.open(ASSET).use { lines(it.readBytes().toString(Charsets.UTF_8)) }

    /**
     * The lines of [text], split at LF. A final LF ends the last line and does not start an empty
     * one. The file is written with LF only, so CR is not treated as a line break.
     */
    fun lines(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val lines = text.split('\n')
        return if (text.endsWith('\n')) lines.dropLast(1) else lines
    }
}
