package dev.tasty.android.remote.git

import androidx.annotation.WorkerThread
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.SftpHandle
import dev.tasty.android.net.SftpResult
import dev.tasty.android.net.SshConnections
import dev.tasty.android.net.SshOwner
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpFileKindRecord
import uniffi.tasty_net.SftpMetadataRecord

/**
 * Whether a worktree's folder is there now, as SFTP sees it. The desktop app's `is_valid` checks
 * that the main worktree's folder exists; this checks the same for every entry, which for a
 * linked worktree is not Git's own validation of its administrative files.
 */
sealed interface WorktreeValidity {
    /** The path is a folder: Explorer can open it. */
    data object Folder : WorktreeValidity

    /** The path exists but is not a folder (a file, a link, something else). */
    data object NotAFolder : WorktreeValidity

    /** Nothing is at the path. */
    data object Missing : WorktreeValidity

    /** The server refused to look (permission). */
    data object Denied : WorktreeValidity

    /** The path cannot be named to SFTP (its bytes are not UTF-8, or the path scheme is not known). */
    data object NoSftpPath : WorktreeValidity

    /** The check did not finish: [failure] (a timeout, a lost session); not known. */
    data class NotChecked(
        val failure: SftpFailure?,
    ) : WorktreeValidity
}

/** One `stat`, as [SftpHandle.stat] gives it. */
fun interface StatPort {
    fun stat(path: String): SftpResult<SftpMetadataRecord>
}

object WorktreeCheck {
    /**
     * The validity of each of [entries], checked with [port] one after the other. Only entries
     * whose path can be named to SFTP under [scheme] are looked at.
     */
    @WorkerThread
    fun check(
        port: StatPort,
        entries: List<WorktreeEntry>,
        scheme: PathScheme?,
    ): List<WorktreeValidity> =
        entries.map { entry ->
            val path = sftpPathOf(entry.path, scheme, entry.pathIsUtf8) ?: return@map WorktreeValidity.NoSftpPath
            validity(port.stat(path))
        }

    /** What one `stat` result says. Any failure but the two named ones leaves the worktree unchecked. */
    @Suppress("ElseCaseInsteadOfExhaustiveWhen")
    fun validity(result: SftpResult<SftpMetadataRecord>): WorktreeValidity =
        when (result) {
            is SftpResult.Ok -> {
                when (result.value.kind) {
                    SftpFileKindRecord.DIR -> {
                        WorktreeValidity.Folder
                    }

                    SftpFileKindRecord.FILE, SftpFileKindRecord.SYMLINK, SftpFileKindRecord.OTHER -> {
                        WorktreeValidity.NotAFolder
                    }
                }
            }

            is SftpResult.Failed -> {
                when (result.failure) {
                    is SftpFailure.NotFound -> WorktreeValidity.Missing
                    is SftpFailure.PermissionDenied -> WorktreeValidity.Denied
                    else -> WorktreeValidity.NotChecked(result.failure)
                }
            }

            is SftpResult.Closed -> {
                WorktreeValidity.NotChecked(null)
            }
        }

    /**
     * Opens an SFTP session of [profileId] for [owner] through [connections], checks [entries] and
     * closes the session at once. An open that fails or stops leaves every entry
     * [WorktreeValidity.NotChecked]. Call it only where Explorer can open a worktree at all
     * ([GitUse.crossing]).
     */
    @WorkerThread
    fun checkOpening(
        connections: SshConnections,
        owner: SshOwner,
        profileId: String,
        entries: List<WorktreeEntry>,
        scheme: PathScheme?,
    ): List<WorktreeValidity> {
        val handle =
            when (val opened = connections.openSftp(owner, profileId).await()) {
                is OpenResult.Opened -> opened.value
                is OpenResult.Failed, is OpenResult.Stopped -> return entries.map { WorktreeValidity.NotChecked(null) }
            }
        try {
            return check(handle::stat, entries, scheme)
        } finally {
            handle.close()
        }
    }
}
