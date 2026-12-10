package dev.tasty.android.ui.remote

import androidx.annotation.WorkerThread
import dev.tasty.android.AppNet
import dev.tasty.android.net.SshNotice
import dev.tasty.android.remote.git.Availability
import dev.tasty.android.remote.git.ConnectionValue
import dev.tasty.android.remote.git.GitBackend
import dev.tasty.android.remote.git.GitFault
import dev.tasty.android.remote.git.GitUse
import dev.tasty.android.remote.git.ProbeOutcome
import dev.tasty.android.remote.git.RemoteGit
import dev.tasty.android.remote.git.UnavailableReason

/** Whether the folder Explorer shows can open in Git, as its Git row tells it. */
sealed interface FolderGit {
    /** Not known yet: the check runs, or could not tell (the probe did not run through). */
    data object NotChecked : FolderGit

    /** A condition does not hold: [reason] says which. */
    data class Off(
        val reason: UnavailableReason,
    ) : FolderGit

    /** The folder opens in Git. */
    data object On : FolderGit

    companion object {
        /**
         * What a probe's [outcome] says, with [sftp] read only once the probe found something: a
         * probe whose own reading could not stand for a connection is off as the shell is (no
         * command could be matched to it); a probe that did not run through tells nothing.
         */
        fun of(
            outcome: ProbeOutcome,
            sftp: () -> ConnectionValue?,
        ): FolderGit =
            when (outcome) {
                is ProbeOutcome.Ready -> {
                    when (val way = GitUse.folderToGit(outcome.result, sftp())) {
                        Availability.Available -> On
                        is Availability.Unavailable -> Off(way.reason)
                    }
                }

                is ProbeOutcome.Failed -> {
                    val target = GitFault.Unavailable(UnavailableReason.TargetDiffers)
                    if (outcome.fault == target) Off(UnavailableReason.TargetDiffers) else NotChecked
                }

                ProbeOutcome.Late -> {
                    NotChecked
                }
            }
    }
}

/** The check of one Explorer's [FolderGit], so Explorer's rules can be tested with a fake. */
interface FolderGitCheck {
    /** Probes the host (or takes the kept probe) and reads where SFTP goes. Blocks on the network. */
    @WorkerThread
    fun check(): FolderGit

    /** Stops what the check runs; no check runs after it. */
    @WorkerThread
    fun release()
}

/**
 * The check of [profileId] through the app's connections. It is an owner of its own, so the probe's
 * command and the readings it waits for never touch Explorer's session, and keeps the probe in the
 * process's memory the Git page uses: a host probed once is not probed again.
 */
class AppFolderGitCheck(
    private val net: AppNet,
    private val profileId: String,
) : FolderGitCheck,
    ScreenOwner {
    override val kind = OwnerKind.Explorer

    private val git = RemoteGit(GitBackend.of(net.connections, net.profiles, net.sshFolder), appProbes)

    override fun check(): FolderGit =
        FolderGit.of(git.probe(this, profileId)) {
            sftpConnectionValue(net.connections, net.sshFolder, this, profileId)
        }

    // Its commands end with the check; what the app closes shows on the next check.
    override fun onNotice(notice: SshNotice) = Unit

    override fun release() = net.connections.release(this)
}
