package dev.tasty.android.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.IconRef
import dev.tasty.android.settings.QuickEntry
import dev.tasty.android.settings.UserIcon
import dev.tasty.android.settings.Words
import io.github.tasty_terminal.tasty.R
import java.util.concurrent.ConcurrentHashMap
import dev.tasty.android.ui.TastyTokens as T

/** The icons a button can take from the app, by their names in the design canon, in the order the Icon page lists them. */
val QUICK_ICONS: List<Pair<String, ImageVector>> =
    listOf(
        "plus" to TastyIcons.plus,
        "close" to TastyIcons.close,
        "split" to TastyIcons.split,
        "splitH" to TastyIcons.splitH,
        "layers" to TastyIcons.layers,
        "terminal" to TastyIcons.terminal,
        "list" to TastyIcons.list,
        "star" to TastyIcons.star,
        "rocket" to TastyIcons.rocket,
        "command" to TastyIcons.command,
    )

/** The content description of the app's icon [name]. */
@Composable
fun quickIconLabel(name: String): String =
    stringResource(
        when (name) {
            "plus" -> R.string.qa_icon_plus
            "close" -> R.string.qa_icon_close
            "split" -> R.string.qa_icon_split
            "splitH" -> R.string.qa_icon_splitH
            "layers" -> R.string.qa_icon_layers
            "terminal" -> R.string.qa_icon_terminal
            "star" -> R.string.qa_icon_star
            "rocket" -> R.string.qa_icon_rocket
            "command" -> R.string.qa_icon_command
            else -> R.string.qa_icon_list
        },
    )

/** The icon a new button of its kind starts with. */
fun defaultIcon(entry: QuickEntry): IconRef.Tasty = IconRef.Tasty(if (entry is QuickEntry.Menu) "list" else "plus")

/** [this] as shown: the given or typed words, or [default]. */
@Composable
fun Words.or(default: String): String =
    when (this) {
        Words.Default -> default
        is Words.Given -> stringResource(key.text)
        is Words.ActionName -> stringResource(action.label)
        is Words.Own -> text
    }

/** The name of a button or item as shown: its own, or the action's name, or `Custom N` for a menu. */
@Composable
fun QuickEntry.label(): String =
    when (this) {
        is QuickEntry.Run -> name.or(stringResource(action.label))
        is QuickEntry.Menu -> name.or(stringResource(R.string.qa_menu_default, number))
    }

/** The name of [entry] when it has its default one. */
@Composable
fun defaultLabel(entry: QuickEntry): String =
    when (entry) {
        is QuickEntry.Run -> stringResource(entry.action.label)
        is QuickEntry.Menu -> stringResource(R.string.qa_menu_default, entry.number)
    }

/** A menu's description as shown, or null when it has none. */
@Composable
fun QuickEntry.Menu.noteText(): String? = note.or("").takeIf { it.isNotBlank() }

/**
 * A button's [icon], [size] square. An app icon and an SVG in the theme's color are drawn
 * in [ink]; an SVG in its file's colors keeps them, dimmed by [T.STATE_DIM_OPACITY] when the
 * button is not [enabled]. An icon that cannot be drawn shows its kind's default icon ([fallback]).
 */
@Composable
fun QuickIcon(
    icon: IconRef?,
    fallback: IconRef.Tasty,
    ink: Color,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    user: UserIcon? = null,
    size: Dp = T.iconSizeMd,
) {
    val sized = modifier.size(size)
    if (icon is IconRef.User) {
        val vector = userIconVector(icon.file)
        if (vector != null) {
            if (user?.colored == true) {
                Image(
                    rememberVectorPainter(vector),
                    contentDescription = null,
                    modifier = sized.alpha(if (enabled) 1f else T.STATE_DIM_OPACITY),
                )
            } else {
                Icon(vector, contentDescription = null, tint = ink, modifier = sized)
            }
            return
        }
    }
    val name = (icon as? IconRef.Tasty)?.name ?: fallback.name
    val vector = QUICK_ICONS.firstOrNull { it.first == name }?.second ?: TastyIcons.list
    Icon(vector, contentDescription = null, tint = ink, modifier = sized)
}

/** Whether [icon] has a drawing: the app knows its name, or the user's file can be read and drawn. */
@Composable
fun canDraw(icon: IconRef): Boolean =
    when (icon) {
        is IconRef.Tasty -> QUICK_ICONS.any { it.first == icon.name }
        is IconRef.User -> userIconVector(icon.file) != null
    }

/** The drawing of the user's icon [file], read once a process; null when it cannot be drawn. */
@Composable
private fun userIconVector(file: String): ImageVector? {
    val context = LocalContext.current
    return remember(file) {
        UserIconCache.vectors
            .getOrPut(file) {
                val bytes = AppSettings.of(context).iconBytes(file)
                val read = bytes?.let(SvgIcon::read)
                Drawn((read as? SvgRead.Drawn)?.drawing?.let { runCatching { it.toVector() }.getOrNull() })
            }.vector
    }
}

private class Drawn(
    val vector: ImageVector?,
)

/** The user's icons already drawn, by file. A file's content never changes: a new SVG gets a new file. */
private object UserIconCache {
    val vectors = ConcurrentHashMap<String, Drawn>()
}
