package dev.tasty.android.ui.remote

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * A page the remote page can move to from a host, such as Explorer or Git. Each feature makes its
 * own in its own files and adds one line to [RemoteDestinations.all]; the remote page knows only
 * this interface.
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

    /**
     * The page of the profile [profileId] at [path] (null: the destination's own start). It moves
     * on through [navigator]. [keep] says whether the page is kept while another destination covers
     * it ([KeptPages]); a page that does not keep its state ignores it.
     */
    @Composable
    fun Page(
        profileId: String,
        path: String?,
        navigator: RemoteNavigator,
        keep: PageKeep,
    )
}

/** The words of the popup that asks for a destination's path: its title, the field's hint and the confirm button. */
data class PathPrompt(
    @param:StringRes val title: Int,
    @param:StringRes val hint: Int,
    @param:StringRes val confirm: Int,
)

/** How a destination's page moves: to another destination of the same profile, to its settings check, or back. */
interface RemoteNavigator {
    /** Opens the destination [id] for [profileId] at [path]; nothing when there is none or the path is missing. */
    fun open(
        id: String,
        profileId: String,
        path: String?,
    )

    /** Goes back to the page before. */
    fun back()

    /**
     * Opens the settings check of [profileId] ([InspectPage]) with Check a command holding
     * [command], the exact command a page sends; null opens it as the host page does.
     */
    fun inspect(
        profileId: String,
        command: String?,
    )

    /** Goes to the Remote page, the list of hosts, leaving the pages over it. */
    fun toHosts()
}

/** Where the remote page is: a destination of a profile at a path. */
data class RemotePlace(
    val destination: String,
    val profileId: String,
    val path: String?,
)

/** The destinations the remote page offers, in menu order. */
object RemoteDestinations {
    /**
     * The registered destinations. A feature adds its line here and nothing else in this file;
     * the remote Explorer (`openExplorer(profileId, path?)`) goes before Git.
     */
    val all: List<RemoteDestination> =
        listOf(
            // One line for each feature: Explorer, then Git.
            ExplorerDestination,
            GitDestination,
        )

    /** The destination [id], or null when none is registered under it. */
    fun find(id: String): RemoteDestination? = all.firstOrNull { it.id == id }

    /**
     * The place to show for a move to [id], or null when it cannot open: no such destination, or
     * a destination that needs a path got none.
     */
    fun place(
        id: String,
        profileId: String,
        path: String?,
    ): RemotePlace? {
        val destination = find(id) ?: return null
        if (destination.needsPath && path == null) return null
        return RemotePlace(id, profileId, path)
    }
}
