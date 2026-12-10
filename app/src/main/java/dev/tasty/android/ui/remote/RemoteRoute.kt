package dev.tasty.android.ui.remote

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel

/** A page of the remote screens, as their back stack keeps it. */
sealed interface RemoteRoute {
    /** The Remote page: the hosts and the sessions. */
    data object Hosts : RemoteRoute

    /** The host page of the profile [profileId]. */
    data class Host(
        val profileId: String,
    ) : RemoteRoute

    /** The settings check of the host [profileId] ([InspectPage]), Check a command holding [command] when given. */
    data class Inspect(
        val profileId: String,
        val command: String? = null,
    ) : RemoteRoute

    /** The form that adds a host ([AddHostPage]). */
    data object AddHost : RemoteRoute

    /** The app's SSH config ([ConfigPage]). */
    data object Config : RemoteRoute

    /** The keys the app keeps ([KeysPage]). */
    data object Keys : RemoteRoute

    /** A destination of a host, such as Explorer or Git ([RemoteDestinations]). */
    data class Destination(
        val place: RemotePlace,
    ) : RemoteRoute

    companion object {
        // The unit separator cannot be in an ID or a destination name, and a path holds no control character.
        private const val SEPARATOR = '\u001F'
        private const val HOSTS = "hosts"
        private const val HOST = "host"
        private const val DESTINATION = "destination"
        private const val KEYS = "keys"
        private const val CONFIG = "config"
        private const val ADD_HOST = "add-host"
        private const val INSPECT = "inspect"

        /** [route] as one line of text, to keep across a recreation of the activity. */
        fun encode(route: RemoteRoute): String =
            when (route) {
                is Hosts -> {
                    HOSTS
                }

                is Host -> {
                    listOf(HOST, route.profileId).joinToString(SEPARATOR.toString())
                }

                is Keys -> {
                    KEYS
                }

                is Config -> {
                    CONFIG
                }

                is AddHost -> {
                    ADD_HOST
                }

                is Inspect -> {
                    // A command with the separator in it is left out: the page opens as without one.
                    listOfNotNull(INSPECT, route.profileId, route.command?.takeIf { SEPARATOR !in it })
                        .joinToString(SEPARATOR.toString())
                }

                is Destination -> {
                    val place = route.place
                    listOfNotNull(DESTINATION, place.destination, place.profileId, place.path)
                        .joinToString(SEPARATOR.toString())
                }
            }

        /** The route [text] encodes, or null for text that is not one. */
        fun decode(text: String): RemoteRoute? {
            val parts = text.split(SEPARATOR)
            return when {
                parts == listOf(HOSTS) -> {
                    Hosts
                }

                parts.size == 2 && parts[0] == HOST -> {
                    Host(parts[1])
                }

                parts == listOf(KEYS) -> {
                    Keys
                }

                parts == listOf(CONFIG) -> {
                    Config
                }

                parts == listOf(ADD_HOST) -> {
                    AddHost
                }

                parts.size in 2..3 && parts[0] == INSPECT -> {
                    Inspect(parts[1], parts.getOrNull(2))
                }

                parts.size in 3..4 && parts[0] == DESTINATION -> {
                    Destination(RemotePlace(parts[1], parts[2], parts.getOrNull(3)))
                }

                else -> {
                    null
                }
            }
        }

        /** Keeps a back stack as its encoded routes; one that reads as none starts at the Remote page. */
        val StackSaver: Saver<List<RemoteRoute>, Any> =
            listSaver(
                save = { stack -> stack.map(::encode) },
                restore = { saved -> saved.mapNotNull(::decode).ifEmpty { listOf(Hosts) } },
            )
    }
}

/**
 * How a page that another one covers keeps what it shows: [held] says it is kept now, and [slot]
 * is its place in the stack, under which [KeptPages] holds it until it leaves the stack.
 */
class PageKeep(
    val held: () -> Boolean,
    val slot: String,
)

/**
 * The pages another page covers that keep their state, by their place in the stack ([keep]), and
 * the key of what each one releases ([drop]) when it leaves the stack without showing again. It
 * lives where the pages' state does, across a recreation of the activity, so a page that leaves
 * after one is released all the same.
 */
class KeptPages(
    private val drop: (key: String) -> Unit,
) {
    // Each kept page's key and what releases it.
    private val kept = LinkedHashMap<String, Pair<String, (String) -> Unit>>()

    /**
     * Keeps the page at [slot] while another covers it; [key] is what it releases, and [release]
     * releases it (the host pages' [drop] unless the page keeps its state elsewhere).
     */
    @Synchronized
    fun keep(
        slot: String,
        key: String,
        release: (key: String) -> Unit = drop,
    ) {
        kept[slot] = key to release
    }

    /** Whether the page at [slot] is kept. */
    @Synchronized
    fun holds(slot: String): Boolean = slot in kept

    /**
     * Settles the kept pages with the stack, its [slots] bottom first: the page on top shows again
     * and is no longer kept, and each one no longer in the stack is released. Returns the slots
     * released.
     */
    @Synchronized
    fun settle(slots: List<String>): List<String> {
        slots.lastOrNull()?.let(kept::remove)
        val gone = kept.keys.filter { it !in slots }
        for (slot in gone) kept.remove(slot)?.let { (key, release) -> release(key) }
        return gone
    }

    /** Releases every kept page: the screens they were in closed. */
    @Synchronized
    fun dropAll() {
        val all = kept.values.toList()
        kept.clear()
        for ((key, release) in all) release(key)
    }

    companion object {
        /**
         * Whether the page at [slot] of [stack] keeps its state: a host page, Explorer or Git with
         * a destination, such as Explorer or Git, right over it, so Explorer shows the folder it
         * showed when the user comes back from Git, and Git the view it showed when the user comes
         * back from Explorer. Under the keys, the SSH config or the settings
         * check a host page starts anew, so what those change shows when it comes back.
         */
        fun keptUnder(
            stack: List<RemoteRoute>,
            slot: String,
        ): Boolean {
            val index = slotsOf(stack).indexOf(slot)
            return index >= 0 &&
                keeps(stack[index]) &&
                stack.getOrNull(index + 1) is RemoteRoute.Destination
        }

        /** Whether [route] is a page that keeps its state under a destination. */
        fun keeps(route: RemoteRoute): Boolean =
            route is RemoteRoute.Host ||
                (route as? RemoteRoute.Destination)?.place?.destination in KEPT_DESTINATIONS

        // The destinations that keep their state under another: what they read takes a while.
        private val KEPT_DESTINATIONS = setOf(ExplorerDestination.id, GitDestination.id)

        /**
         * The pages of [before] no longer in [now], both by their place ([slotsOf]): what they saved
         * goes, whether they left from the top or from under another.
         */
        fun leftBetween(
            before: List<String>,
            now: List<String>,
        ): List<String> = before.filter { it !in now }

        /** Each page of [stack] by its place and route. */
        fun slotsOf(stack: List<RemoteRoute>): List<String> =
            stack.mapIndexed { index, route -> "$index\u001F${RemoteRoute.encode(route)}" }
    }
}

/**
 * The remote screens over the workspace, from the Remote page down: one page at a time, the last
 * one opened on top. Back goes to the page before, and from the Remote page [onClose] closes them.
 * The stack is kept across a recreation of the activity; what a page shows is read again. A host
 * page, Explorer or Git under a destination keeps its saved state and its state ([PageKeep], [KeptPages])
 * until it leaves the stack; under any other page it starts anew. A page that leaves the stack, from
 * the top or from under another, leaves no saved state for a page opened later at its place.
 *
 * A host page that ends, its host deleted, goes back to the Remote page with the band of what
 * happened ([RemotePage]'s `band`); leaving that page ends the band.
 */
@Composable
fun RemoteScreen(onClose: () -> Unit) {
    var stack by rememberSaveable(stateSaver = RemoteRoute.StackSaver) {
        mutableStateOf(listOf<RemoteRoute>(RemoteRoute.Hosts))
    }
    var hostsBand by remember { mutableStateOf<Feedback?>(null) }
    val goBack = {
        if (stack.size > 1) stack = stack.dropLast(1) else onClose()
    }
    val open = { route: RemoteRoute ->
        hostsBand = null
        stack = stack + route
    }
    // Each page in the stack by its place and route; what a kept host page left behind goes when it leaves.
    val keys = KeptPages.slotsOf(stack)
    val holder = rememberSaveableStateHolder()
    val kept = viewModel<HostPages>().kept
    // The pages of the last composition; after a recreation there are none, so nothing goes then.
    val shownBefore = remember { ArrayList<String>() }
    SideEffect {
        for (gone in kept.settle(keys)) holder.removeState(gone)
        // A page closed on top is not kept: what it saved goes with it.
        for (gone in KeptPages.leftBetween(shownBefore, keys)) holder.removeState(gone)
        shownBefore.clear()
        shownBefore.addAll(keys)
        // A page under another that is not kept shows anew when it comes back.
        for (slot in keys.dropLast(1)) if (!kept.holds(slot)) holder.removeState(slot)
    }
    val activity = LocalActivity.current
    DisposableEffect(Unit) {
        onDispose { if (activity?.isChangingConfigurations != true) kept.dropAll() }
    }
    val navigator =
        object : RemoteNavigator {
            override fun open(
                id: String,
                profileId: String,
                path: String?,
            ) {
                RemoteDestinations.place(id, profileId, path)?.let { stack = stack + RemoteRoute.Destination(it) }
            }

            override fun back() = goBack()

            override fun inspect(
                profileId: String,
                command: String?,
            ) {
                stack = stack + RemoteRoute.Inspect(profileId, command)
            }

            override fun toHosts() {
                stack = listOf(RemoteRoute.Hosts)
            }
        }
    val top = stack.last()
    // Only the host page, Explorer and Git keep their saved state under a destination; the others start anew.
    KeptPage(holder.takeIf { KeptPages.keeps(top) }, keys.last()) {
        when (top) {
            is RemoteRoute.Hosts -> {
                RemotePage(
                    onBack = goBack,
                    onOpenHost = { id -> open(RemoteRoute.Host(id)) },
                    band = hostsBand,
                    onCloseBand = { hostsBand = null },
                    onKeys = { open(RemoteRoute.Keys) },
                    onEditConfig = { open(RemoteRoute.Config) },
                    onAddHost = { open(RemoteRoute.AddHost) },
                )
            }

            is RemoteRoute.Host -> {
                val mine = keys.last()
                HostPage(
                    profileId = top.profileId,
                    onBack = goBack,
                    onOpen = { id, path -> navigator.open(id, top.profileId, path) },
                    onEnded = { band ->
                        hostsBand = band
                        stack = listOf(RemoteRoute.Hosts)
                    },
                    onKeys = { open(RemoteRoute.Keys) },
                    onEditConfig = { open(RemoteRoute.Config) },
                    onInspect = { open(RemoteRoute.Inspect(top.profileId)) },
                    keep = PageKeep({ KeptPages.keptUnder(stack, mine) }, mine),
                )
            }

            is RemoteRoute.Inspect -> {
                InspectPage(top.profileId, onBack = goBack, command = top.command)
            }

            is RemoteRoute.Keys -> {
                KeysPage(onBack = goBack)
            }

            is RemoteRoute.AddHost -> {
                // The new host's page takes this page's place, with the Remote page under it.
                AddHostPage(
                    onBack = goBack,
                    onAdded = { id -> stack = listOf(RemoteRoute.Hosts, RemoteRoute.Host(id)) },
                )
            }

            is RemoteRoute.Config -> {
                ConfigPage(onBack = goBack, onGoRemote = { stack = listOf(RemoteRoute.Hosts) })
            }

            is RemoteRoute.Destination -> {
                val destination = RemoteDestinations.find(top.place.destination)
                if (destination != null) {
                    val mine = keys.last()
                    val keep = PageKeep({ KeptPages.keptUnder(stack, mine) }, mine)
                    destination.Page(top.place.profileId, top.place.path, navigator, keep)
                } else {
                    // A destination this build does not have, such as one kept from another build.
                    LaunchedEffect(top) { goBack() }
                }
            }
        }
    }
}

/** A page of the stack, under its [key], with what [holder] saved of it while another covered it. */
@Composable
private fun KeptPage(
    holder: SaveableStateHolder?,
    key: String,
    content: @Composable () -> Unit,
) {
    key(key) {
        if (holder != null) holder.SaveableStateProvider(key, content) else content()
    }
}
