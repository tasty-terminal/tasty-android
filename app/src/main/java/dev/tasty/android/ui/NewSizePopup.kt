package dev.tasty.android.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.ScreenSize
import dev.tasty.android.settings.ScreenSizes
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import dev.tasty.android.ui.TastyTokens as T

/** The size of the app's window now. An open on-screen keyboard takes nothing from it. */
@Composable
internal fun windowSize(): ScreenSize {
    val split = LocalActivity.current?.isInMultiWindowMode == true
    val size = LocalWindowInfo.current.containerSize
    return with(LocalDensity.current) {
        ScreenSize(
            size.width
                .toDp()
                .value
                .roundToInt(),
            size.height
                .toDp()
                .value
                .roundToInt(),
            split,
        )
    }
}

/** The name of the size: the way it is longer, a square as portrait, and whether the screen is split. */
@Composable
internal fun ScreenSize.name(): String =
    stringResource(
        when {
            landscape && split -> R.string.size_landscape_split
            landscape -> R.string.size_landscape
            split -> R.string.size_portrait_split
            else -> R.string.size_portrait
        },
    )

/** The size in a sentence: its name, then its numbers. */
@Composable
internal fun ScreenSize.named(): String = stringResource(R.string.size_named, name(), numbers)

/** Whether the size of the window is to be asked about. */
internal class NewSize(
    private val window: ScreenSize,
    known: Boolean,
    rested: Boolean,
    private val declined: MutableState<String?>,
) {
    /** The window rests at a new size, and the question was not closed without an answer since it came to it. */
    val asks: Boolean = rested && !known && declined.value != window.numbers

    /** Closes the question without an answer: nothing is kept, and it is asked again the next time. */
    fun decline() {
        declined.value = window.numbers
    }
}

/**
 * Follows [window] and tells [settings] each size it comes to rest at, so the first one is set up
 * and the app knows which known one came last. A window being resized or turned does not rest.
 */
@Composable
internal fun rememberNewSize(
    window: ScreenSize,
    sizes: ScreenSizes,
    settings: AppSettings,
): NewSize {
    val declined = rememberSaveable { mutableStateOf<String?>(null) }
    var rested by remember { mutableStateOf<ScreenSize?>(null) }
    val known = sizes.known(window)
    LaunchedEffect(window) {
        if (window.width <= 0 || window.height <= 0) return@LaunchedEffect
        if (declined.value != window.numbers) declined.value = null
        delay(REST_MILLIS)
        settings.updateSizes { it.rested(window) }
        rested = window
    }
    LaunchedEffect(known) { if (known) declined.value = null }
    return NewSize(window, known, rested == window, declined)
}

/**
 * The question a size that is new opens: the settings of the size used before, or settings of its
 * own, a copy of what is on screen or the default layout. Closing it answers nothing. In an area too
 * short for it the words and the buttons scroll as one under the title ([ScrollingWhole]).
 */
@Composable
internal fun NewSizePopup(
    window: ScreenSize,
    sizes: ScreenSizes,
    settings: AppSettings,
    onDismiss: () -> Unit,
) {
    val before = sizes.before(window) ?: return
    PopupFrame(stringResource(R.string.size_new_title), onDismiss, width = T.androidPopupWideWidth) {
        ScrollingWhole { parts ->
            Column(
                Modifier.padding(
                    start = T.androidPopupPaddingX,
                    end = T.androidPopupPaddingX,
                    top = T.androidPopupPaddingX,
                ),
                verticalArrangement = Arrangement.spacedBy(T.spaceSm),
            ) {
                parts.Words(
                    stringResource(R.string.size_new_body, window.named(), before.named()),
                    color = T.textPrimary,
                    fontSize = T.androidPopupFontSize,
                )
                parts.Words(
                    stringResource(R.string.size_new_later),
                    color = T.textSecondary,
                    fontSize = T.fontSizeCaption,
                    lineHeight = T.lineHeightUi,
                )
            }
            PopupButtons(
                listOf(
                    PopupAction(stringResource(R.string.size_new_same), primary = false) {
                        settings.updateSizes { it.shared(window, before).rested(window) }
                    },
                    PopupAction(stringResource(R.string.size_new_own), primary = false) {
                        settings.updateSizes { it.setUp(window).rested(window) }
                    },
                    PopupAction(stringResource(R.string.size_new_default), primary = true) {
                        settings.updateSizes { it.defaulted(window).rested(window) }
                    },
                ),
                part = { Modifier.part(parts, it) },
            )
        }
    }
}

/** How long the window keeps a size before it counts as resting there. */
private const val REST_MILLIS = 600L
