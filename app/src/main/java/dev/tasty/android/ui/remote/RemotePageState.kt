package dev.tasty.android.ui.remote

import android.content.Context
import androidx.annotation.WorkerThread
import dev.tasty.android.AppNet
import dev.tasty.android.core.ProfileShell
import dev.tasty.android.core.SshProfile
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.core.sshAliasDestinationProblem
import dev.tasty.android.net.HostEndpoint
import dev.tasty.android.net.HostEndpoints
import dev.tasty.android.net.KeyVaultException
import dev.tasty.android.net.ProfilesSetAsideNote
import uniffi.tasty_net.SshSessionCauseKind
import uniffi.tasty_net.SshSessionRecord
import uniffi.tasty_net.SshSessionStateKind

/** A host as the Remote page lists it: its profile and its problems. */
data class HostEntry(
    val profile: SshProfile,
    val problems: List<HostProblem>,
)

/** What the Remote page shows of the hosts file. */
sealed interface HostsLoad {
    /** Reading it. */
    data object Loading : HostsLoad

    /**
     * Read: the [hosts] in the file's order. [setAside] says the app set an unusable file aside
     * since the page last told it, so the page tells it once.
     */
    data class Loaded(
        val hosts: List<HostEntry>,
        val setAside: Boolean,
    ) : HostsLoad

    /** The file could not be opened or read; it was left as it is. */
    data class Failed(
        val failure: SshProfileException,
    ) : HostsLoad
}

/**
 * The note that the app set an unusable hosts file aside, as the Remote page uses it: a read of
 * the hosts looks at it ([peek]), and the page takes it once its band is on screen ([take]), so a
 * page that goes before it showed the band leaves the note to the next one.
 */
interface SetAsideNote {
    fun peek(): Boolean

    fun take()

    companion object {
        /** The note in the app's storage ([ProfilesSetAsideNote]). */
        fun of(context: Context): SetAsideNote =
            object : SetAsideNote {
                override fun peek() = ProfilesSetAsideNote.peek(context)

                override fun take() {
                    ProfilesSetAsideNote.take(context)
                }
            }
    }
}

/**
 * The band of the Remote page that says the hosts file was set aside. It shows once for a read
 * that found the note ([afterRead]) and stays closed once closed ([closed]), also for the same
 * read; [told] says the band was put up, so the note is to be taken ([takesNote]).
 */
data class SetAsideBand(
    val shown: Boolean = false,
    val told: Boolean = false,
) {
    /** After a read of the hosts that found the note ([setAside]) or not. */
    fun afterRead(setAside: Boolean): SetAsideBand =
        if (setAside && !told) SetAsideBand(shown = true, told = true) else this

    fun closed(): SetAsideBand = copy(shown = false)

    /** Whether the note a read found ([setAside]) is to be taken now: its band was put up. */
    fun takesNote(setAside: Boolean): Boolean = setAside && told
}

/**
 * Reads the hosts of the app, their problems, and whether the hosts file was set aside since the
 * page last said so ([note]; it stays until the page takes it). Reading the file the first time
 * may set an unusable one aside ([dev.tasty.android.net.SshProfiles]).
 */
@WorkerThread
fun readHosts(
    context: Context,
    note: SetAsideNote,
): HostsLoad {
    val net = AppNet.of(context)
    val profiles =
        try {
            net.profiles.list()
        } catch (failure: SshProfileException) {
            return HostsLoad.Failed(failure)
        }
    val setAside = note.peek()
    val stored =
        try {
            net.keys.names().toSet()
        } catch (_: KeyVaultException) {
            // The stored keys could not be listed: no key is called missing.
            null
        }
    val hosts =
        profiles.map { profile ->
            val notDestination = sshAliasDestinationProblem(profile.alias) != null
            HostEntry(profile, HostProblems.of(profile, notDestination, stored))
        }
    return HostsLoad.Loaded(hosts, setAside)
}

/** The shell value as SSH settings write it; it is a value, not translated. */
fun shellValue(shell: ProfileShell): String =
    when (shell) {
        ProfileShell.AUTO -> "auto"
        ProfileShell.POSIX -> "posix"
        ProfileShell.POWER_SHELL -> "powershell"
        ProfileShell.CMD -> "cmd"
    }

/** A session closed recently, as the Remote page lists it. */
data class ClosedSession(
    /** The profile the session belongs to, or null when no single one does. */
    val profileId: String?,
    /** The session's user, host and port, written as SSH takes them: `user@host`, `:port` when not 22. */
    val destination: String,
    val cause: SshSessionCauseKind?,
    /** The record's text, for a cause this version does not know. */
    val text: String,
    val retryable: Boolean,
)

/** The sessions of the app, counted and matched with the profiles. */
data class SessionSummary(
    val open: Int,
    val closed: List<ClosedSession>,
    /** Open sessions by profile ID, for the profiles that alone answer to them. */
    val openByProfile: Map<String, Int>,
    /** Closed sessions by profile ID, likewise. */
    val closedByProfile: Map<String, Int>,
) {
    companion object {
        val NONE = SessionSummary(0, emptyList(), emptyMap(), emptyMap())

        /**
         * [records] in the library's order, each matched with [endpoints] among the [profiles]
         * (IDs) ([HostEndpoints.owner]).
         */
        fun of(
            records: List<SshSessionRecord>,
            endpoints: Map<String, HostEndpoint>,
            profiles: Set<String>,
        ): SessionSummary {
            var open = 0
            val closed = mutableListOf<ClosedSession>()
            val openBy = mutableMapOf<String, Int>()
            val closedBy = mutableMapOf<String, Int>()
            for (record in records) {
                val owner = HostEndpoints.owner(record, endpoints, profiles)
                when (record.state) {
                    SshSessionStateKind.OPEN -> {
                        open++
                        owner?.let { openBy[it] = (openBy[it] ?: 0) + 1 }
                    }

                    SshSessionStateKind.CLOSED -> {
                        val cause = record.cause
                        closed +=
                            ClosedSession(
                                owner,
                                destination(record),
                                cause?.kind,
                                cause?.text.orEmpty(),
                                cause?.retryable == true,
                            )
                        owner?.let { closedBy[it] = (closedBy[it] ?: 0) + 1 }
                    }
                }
            }
            return SessionSummary(open, closed, openBy, closedBy)
        }

        /** `user@host`, with `:port` when the port is not 22; the host alone when there is no user. */
        fun destination(record: SshSessionRecord): String {
            val port = record.port?.toInt() ?: HostEndpoints.DEFAULT_PORT
            val user = record.user?.let { "$it@" }.orEmpty()
            val end = if (port == HostEndpoints.DEFAULT_PORT) "" else ":$port"
            return "$user${record.host}$end"
        }
    }
}
