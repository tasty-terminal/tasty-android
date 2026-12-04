package dev.tasty.android.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import uniffi.tasty_net.SshSessionRecord

/**
 * Where a profile connects in effect: the host name, port and user the SSH configuration gives
 * it, as a read of the configuration ([SshConnections.inspect]) said. [user] is null when the
 * configuration gives none.
 */
data class HostEndpoint(
    val host: String,
    val port: Int,
    val user: String?,
)

/**
 * The endpoints of the profiles, for this process: a screen notes one after it read it
 * ([remember]), and the list of SSH sessions, which gives each session's host, port and user
 * but not the profile, reads them to tell which profile a session belongs to ([owner]).
 *
 * Only what was read in this process is known, and a read is not done again by itself: an
 * endpoint is dropped when its profile changes or goes ([drop]). A session belongs to a profile
 * only while the endpoints of all the profiles are known and that one alone answers to it.
 */
class HostEndpoints {
    private val known = MutableStateFlow<Map<String, HostEndpoint>>(emptyMap())

    /** The endpoints known now, by profile ID. */
    val all: StateFlow<Map<String, HostEndpoint>> = known.asStateFlow()

    /** Notes [endpoint] as where the profile [profileId] connects. */
    fun remember(
        profileId: String,
        endpoint: HostEndpoint,
    ) {
        known.update { it + (profileId to endpoint) }
    }

    /** Drops what is known of the profile [profileId]. */
    fun drop(profileId: String) {
        known.update { it - profileId }
    }

    companion object {
        /** The port of a session record that gives none. */
        const val DEFAULT_PORT = 22

        /**
         * The profile the session [record] belongs to among the [profiles] (IDs): the one profile
         * whose endpoint in [endpoints] is the session's host, port and user. Null when none is or
         * more than one, and when the endpoint of any of the profiles is not known: another one
         * could answer to the session as well.
         */
        fun owner(
            record: SshSessionRecord,
            endpoints: Map<String, HostEndpoint>,
            profiles: Set<String>,
        ): String? {
            if (profiles.isEmpty() || !endpoints.keys.containsAll(profiles)) return null
            val port = record.port?.toInt() ?: DEFAULT_PORT
            val matches =
                profiles.filter { id ->
                    val endpoint = endpoints.getValue(id)
                    endpoint.host == record.host && endpoint.port == port && endpoint.user == record.user
                }
            return matches.singleOrNull()
        }
    }
}
