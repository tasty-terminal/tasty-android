package dev.tasty.android.ui.remote

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import dev.tasty.android.ui.TastyIcons
import io.github.tasty_terminal.tasty.R

/**
 * Something the host page opens for its host, such as Explorer or Git. Each feature makes its own
 * in its own files and adds one line to [RemoteDestinations.all]; the host page knows only this
 * interface, and the workspace opens it: Explorer in a tab, Git in a popup.
 */
interface RemoteDestination {
    /** A fixed name of the destination, used to move to it ("explorer", "git"). */
    val id: String

    /** The label of the destination in a host's menu. */
    @get:StringRes
    val label: Int

    /** The glyph of the destination's row on the host page. */
    val icon: ImageVector

    /** The second line of the destination's row on the host page: what it shows. */
    @get:StringRes
    val detail: Int

    /** Whether the destination needs a path to open (Git does, Explorer starts at the home). */
    val needsPath: Boolean

    /** The popup that asks for the path of a destination that [needsPath]; null for one that does not. */
    val pathPrompt: PathPrompt? get() = null
}

/** The words of the popup that asks for a destination's path: its title, the field's hint and the confirm button. */
data class PathPrompt(
    @param:StringRes val title: Int,
    @param:StringRes val hint: Int,
    @param:StringRes val confirm: Int,
)

/** The destinations the remote page offers, in menu order. */
object RemoteDestinations {
    /**
     * The registered destinations. A feature adds its line here and nothing else in this file;
     * the remote Explorer (`openExplorer(profileId, path?)`) goes before Git.
     */
    val all: List<RemoteDestination> =
        listOf(
            ShellDestination,
            WorkspacesDestination,
            ExplorerDestination,
            GitDestination,
        )

    /** The destination [id], or null when none is registered under it. */
    fun find(id: String): RemoteDestination? = all.firstOrNull { it.id == id }
}

object ShellDestination : RemoteDestination {
    override val id = "ssh_shell"
    override val label = R.string.host_open_terminal
    override val icon = TastyIcons.terminal
    override val detail = R.string.host_open_terminal_sub
    override val needsPath = false
}

object WorkspacesDestination : RemoteDestination {
    override val id = "tasty_workspaces"
    override val label = R.string.host_open_workspaces
    override val icon = TastyIcons.remote
    override val detail = R.string.host_open_workspaces_sub
    override val needsPath = false
}
