package dev.tasty.android.ui.remote

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

/** A page of the remote screens, as their back stack keeps it. */
sealed interface RemoteRoute {
    /** The Remote page: the hosts and the sessions. */
    data object Hosts : RemoteRoute

    /** The host page of the profile [profileId]. */
    data class Host(
        val profileId: String,
    ) : RemoteRoute

    /** The settings check of the host [profileId] ([InspectPage]). */
    data class Inspect(
        val profileId: String,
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
                    listOf(INSPECT, route.profileId).joinToString(SEPARATOR.toString())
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

                parts.size == 2 && parts[0] == INSPECT -> {
                    Inspect(parts[1])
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
 * The remote screens over the workspace, from the Remote page down: one page at a time, the last
 * one opened on top. Back goes to the page before, and from the Remote page [onClose] closes them.
 * The stack is kept across a recreation of the activity; what a page shows is read again.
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

            override fun toHosts() {
                stack = listOf(RemoteRoute.Hosts)
            }
        }
    val top = stack.last()
    key(stack.size, top) {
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
                )
            }

            is RemoteRoute.Inspect -> {
                InspectPage(top.profileId, onBack = goBack)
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
                    destination.Page(top.place.profileId, top.place.path, navigator)
                } else {
                    // A destination this build does not have, such as one kept from another build.
                    LaunchedEffect(top) { goBack() }
                }
            }
        }
    }
}
