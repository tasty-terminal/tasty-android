package dev.tasty.android.remote.git

import dev.tasty.android.core.ProfileShell
import uniffi.tasty_net.SshInspectionRecord

/** One host a connection reaches: the final target or a jump host. */
data class HostHop(
    val hostname: String,
    val port: Int,
    val user: String?,
)

/**
 * Where a command goes, as the library resolves it for that command: the final target, each
 * `ProxyJump` hop in order, and the app's config generation the resolution was read at. A probe's
 * finding holds only for commands whose value is equal: `Match command` and `Match exec` can send
 * two commands of one profile to different hosts.
 */
data class ConnectionValue(
    val target: HostHop,
    val jumps: List<HostHop>,
    val configGeneration: ULong,
) {
    companion object {
        /**
         * The value of a reading ([SshInspectionRecord]) for one command, or null when it cannot
         * stand for the connection: no target, a refused resolution, or one resolved only in part
         * (a refusal comes with what was resolved up to it). A null value is equal to nothing.
         */
        fun of(
            record: SshInspectionRecord,
            configGeneration: ULong,
        ): ConnectionValue? {
            val target = record.target ?: return null
            if (target.refusal != null) return null
            val resolved = target.resolved ?: return null
            return ConnectionValue(
                HostHop(resolved.hostname, resolved.port.toInt(), resolved.user),
                resolved.proxyJump.map { HostHop(it.hostname, it.port.toInt(), it.user) },
                configGeneration,
            )
        }
    }
}

/** A probe's result, bound to where it ran. */
data class ProbeResult(
    val finding: ProbeFinding,
    /** The profile's shell value the probe was run for. */
    val shellSetting: ProfileShell,
    val connection: ConnectionValue,
)

/**
 * What the app remembers of each profile's last probe, in the process only. A result is kept for
 * the profile's shell value it was run for and dropped once that value changes; the user's
 * chosen shell is never replaced by a probe. Each probe takes a number ([begin]) and its result
 * is kept only while it is still the profile's latest probe ([keep]), so a probe that comes back
 * after a newer one, or after a change of the shell value or of the config, is dropped.
 *
 * Known limit: the reading and the real open read the configuration each on its own, and a change
 * to an `Include`d file made outside the app is not seen by the app's config generation, so equal
 * readings do not prove the open used the same settings.
 */
class ProbeMemory {
    private val results = HashMap<String, ProbeResult>()
    private val latest = HashMap<String, Long>()
    private var counter = 0L

    /** A number for a new probe of [profileId]; it makes every earlier probe's result late. */
    @Synchronized
    fun begin(profileId: String): Long = (++counter).also { latest[profileId] = it }

    /**
     * Keeps [result] for [profileId] when [number] is still its latest probe and the profile's
     * shell value is still [currentShell] and the config generation still [currentGeneration];
     * true when kept.
     */
    @Synchronized
    fun keep(
        profileId: String,
        number: Long,
        result: ProbeResult,
        currentShell: ProfileShell?,
        currentGeneration: ULong,
    ): Boolean {
        if (latest[profileId] != number) return false
        if (currentShell != result.shellSetting || currentGeneration != result.connection.configGeneration) return false
        results[profileId] = result
        return true
    }

    /**
     * The kept result of [profileId] when it was found for [shell]; a result of another shell value
     * is dropped here.
     */
    @Synchronized
    fun get(
        profileId: String,
        shell: ProfileShell,
    ): ProbeResult? {
        val kept = results[profileId] ?: return null
        if (kept.shellSetting != shell) {
            results.remove(profileId)
            return null
        }
        return kept
    }

    /** Drops what is kept of [profileId] (the profile changed or went), and makes its probes late. */
    @Synchronized
    fun forget(profileId: String) {
        results.remove(profileId)
        latest[profileId] = ++counter
    }
}

/** Whether an action can run, and if not, why. */
sealed interface Availability {
    data object Available : Availability

    data class Unavailable(
        val reason: UnavailableReason,
    ) : Availability
}

/** Why an action of the Git screen is off. */
enum class UnavailableReason {
    /** The shell could not be told; the user can choose it. */
    ShellUnknown,

    /** Whether `git` is there could not be told. */
    GitUnknown,

    /** There is no `git`. */
    GitMissing,

    /** The Git version could not be read. */
    VersionUnknown,

    /** Git is older than [GitVersion.MINIMUM]. */
    GitTooOld,

    /** The probe and this command reach different hosts, or a reading could not tell. */
    TargetDiffers,

    /** How paths are written is not known, so a path cannot be carried between Git and SFTP. */
    PathSchemeUnknown,

    /** The SFTP session and the Git command reach different hosts. */
    SftpTargetDiffers,

    /** The shell cannot carry this view's output. */
    ShellCannotCarry,
}

/** The conditions of each action, as pure functions of what was found. */
object GitUse {
    /**
     * Whether Git views can run with [probe] for a command reaching [command]: a known shell, `git`
     * found, a supported version, and the same connection as the probe. A probe that found no `git`
     * says so even when the shell is not known: choosing the shell would not help. The path scheme
     * may be unknown: a path the user types is handed to Git as it is.
     */
    fun views(
        probe: ProbeResult,
        command: ConnectionValue?,
    ): Availability {
        val f = probe.finding
        if (f.git == Probed.Known(false)) return off(UnavailableReason.GitMissing)
        if (f.shell !is Probed.Known) return off(UnavailableReason.ShellUnknown)
        if (f.git !is Probed.Known) return off(UnavailableReason.GitUnknown)
        val version = f.version ?: return off(UnavailableReason.VersionUnknown)
        if (!version.supported) return off(UnavailableReason.GitTooOld)
        if (command == null || command != probe.connection) return off(UnavailableReason.TargetDiffers)
        return Availability.Available
    }

    /** Whether [view] can run in [shell], given [views] for the whole screen. */
    fun view(
        views: Availability,
        shell: ShellKind,
        view: GitView,
    ): Availability {
        if (views !is Availability.Available) return views
        return if (view in RemoteShell.unsupportedViews(shell)) off(UnavailableReason.ShellCannotCarry) else views
    }

    /**
     * Whether a folder can go from Explorer to Git or a worktree from Git to Explorer: the views
     * can run, the path scheme is known, and the SFTP session reaches the same hosts as the Git
     * command ([sftp] and [command] equal; the same path on two hosts is two folders).
     */
    fun crossing(
        probe: ProbeResult,
        command: ConnectionValue?,
        sftp: ConnectionValue?,
    ): Availability {
        val views = views(probe, command)
        if (views !is Availability.Available) return views
        if (probe.finding.path !is Probed.Known) return off(UnavailableReason.PathSchemeUnknown)
        if (sftp == null || sftp != command) return off(UnavailableReason.SftpTargetDiffers)
        return Availability.Available
    }

    /**
     * Whether Explorer's folder can open in Git: the shell known, `git` found, the path scheme
     * known, and the SFTP session reaching the hosts the probe's command reached ([sftp] equal to
     * the probe's connection; the Git page refuses any command whose hosts differ from the probe's).
     * The Git version is left to the Git page, which says it.
     */
    fun folderToGit(
        probe: ProbeResult,
        sftp: ConnectionValue?,
    ): Availability {
        val f = probe.finding
        if (f.git == Probed.Known(false)) return off(UnavailableReason.GitMissing)
        if (f.shell !is Probed.Known) return off(UnavailableReason.ShellUnknown)
        if (f.git !is Probed.Known) return off(UnavailableReason.GitUnknown)
        if (f.path !is Probed.Known) return off(UnavailableReason.PathSchemeUnknown)
        if (sftp == null || sftp != probe.connection) return off(UnavailableReason.SftpTargetDiffers)
        return Availability.Available
    }

    /** Whether the screen can say if `git` is there. */
    fun gitPresence(probe: ProbeResult): Probed<Boolean> = probe.finding.git

    private fun off(reason: UnavailableReason) = Availability.Unavailable(reason)
}
