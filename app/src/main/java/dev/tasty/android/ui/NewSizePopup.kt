package dev.tasty.android.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.Layouts
import dev.tasty.android.settings.ScreenSize
import dev.tasty.android.ui.settings.smallPicture
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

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

/** The first name of a layout made from the defaults of [size]. */
@Composable
internal fun defaultLayoutName(size: ScreenSize): String =
    stringResource(if (size.landscape) R.string.layout_name_landscape else R.string.layout_name_portrait)

/** Writes a number after a name, for [Layouts.freeName]. */
@Composable
internal fun numberedName(): (name: String, number: Int) -> String {
    val resources = LocalResources.current
    return { name, number -> resources.getString(R.string.layout_name_number, name, number) }
}

/**
 * Follows [window] and tells [settings] each size it comes to rest at, so the first one gets its
 * layout and the app knows which known one came last. A window being resized or turned does not rest.
 */
@Composable
internal fun rememberNewSize(
    window: ScreenSize,
    layouts: Layouts,
    settings: AppSettings,
): NewSize {
    val declined = rememberSaveable { mutableStateOf<String?>(null) }
    var rested by remember { mutableStateOf<ScreenSize?>(null) }
    val known = layouts.match(window) != null
    val firstName = defaultLayoutName(window)
    LaunchedEffect(window) {
        if (window.width <= 0 || window.height <= 0) return@LaunchedEffect
        if (declined.value != window.numbers) declined.value = null
        settings.updateLayouts { it.cameTo(window) }
        delay(REST_MILLIS)
        settings.updateLayouts { it.rested(window, firstName) }
        rested = window
    }
    LaunchedEffect(known) { if (known) declined.value = null }
    return NewSize(window, known, rested == window, declined)
}

/**
 * The question a size that is new opens: which layout it shows. First the defaults of its
 * orientation, which become a new active layout, then the active ones, each with its picture at the
 * new size. The defaults are left out when an active layout holds the same, and are not available
 * while no more layouts can be active. Closing it answers nothing.
 */
@Composable
internal fun NewSizePopup(
    window: ScreenSize,
    layouts: Layouts,
    settings: AppSettings,
    onDismiss: () -> Unit,
) {
    val easy by settings.easy.collectAsStateWithLifecycle()
    val pad by settings.pad.collectAsStateWithLifecycle()
    val defaults = LayoutSetup.defaultFor(window)
    val listed = layouts.active.any { it.setup == defaults }
    val full = layouts.active.size >= Layouts.MAX_ACTIVE
    val onScreen = layouts.layout(window)
    val name = defaultLayoutName(window)
    val numbered = numberedName()
    val picture = { setup: LayoutSetup -> smallPicture(window, setup, easy.buttons.size, pad) }
    val first =
        PopupItem.Action(
            stringResource(
                if (window.landscape) R.string.size_defaults_landscape else R.string.size_defaults_portrait,
            ),
            enabled = !full,
            lead = picture(defaults),
        ) { settings.updateLayouts { it.chooseDefault(window, it.freeName(name, numbered)) } }
    val active =
        layouts.active.mapIndexed { index, layout ->
            PopupItem.Action(
                layout.name,
                rule = index == 0 && !listed,
                lead = picture(layout.setup),
                value = if (layout == onScreen) stringResource(R.string.size_now) else null,
            ) { settings.updateLayouts { it.choose(window, layout.id) } }
        }
    ListPopup(
        title = stringResource(R.string.size_new_title),
        sub = window.named(),
        note =
            if (full && !listed) {
                stringResource(R.string.size_new_note_full, Layouts.MAX_ACTIVE)
            } else {
                stringResource(R.string.size_new_note)
            },
        items = if (listed) active else listOf(first) + active,
        onDismiss = onDismiss,
    )
}

/** How long the window keeps a size before it counts as resting there. */
private const val REST_MILLIS = 600L
