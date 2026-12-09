package dev.tasty.android.ui.remote

import androidx.annotation.WorkerThread
import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.AttemptStatus
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.SshConnections
import dev.tasty.android.net.SshOwner
import dev.tasty.android.remote.files.FileSource
import dev.tasty.android.remote.files.RemoteFiles
import kotlinx.coroutines.flow.StateFlow

/** An open SFTP session of a file screen: its files, and the close that ends it. */
interface FilesSession {
    val files: RemoteFiles

    /** Closes the session; its calls then return a closed result. Off the main thread. */
    @WorkerThread
    fun close()
}

/** One open of a file screen's SFTP session. */
interface FilesAttempt {
    val status: StateFlow<AttemptStatus>

    fun cancel()

    fun cancelAhead(ahead: AttemptInfo)

    /** Runs the open on the calling thread; call it once. */
    @WorkerThread
    fun await(): OpenResult<FilesSession>
}

/** What the file screens need of the app's connections, so their rules can be tested with a fake. */
interface FilesLine {
    /** Starts an SFTP open of the screen's host for [owner]. */
    fun start(owner: SshOwner): FilesAttempt

    /** Releases [owner]: its attempts stop and its sessions close. */
    @WorkerThread
    fun release(owner: SshOwner)

    /** Whether the app is in the foreground now, as the connections take attempts. */
    fun foreground(): Boolean
}

/** The file screens of the profile [profileId] through [connections], the app's. */
class AppFilesLine(
    private val connections: SshConnections,
    private val profileId: String,
) : FilesLine {
    override fun start(owner: SshOwner): FilesAttempt {
        val open = connections.openSftp(owner, profileId)
        return object : FilesAttempt {
            override val status = open.status

            override fun cancel() = open.cancel()

            override fun cancelAhead(ahead: AttemptInfo) = open.cancelAhead(ahead)

            override fun await(): OpenResult<FilesSession> =
                when (val result = open.await()) {
                    is OpenResult.Opened -> {
                        val handle = result.value
                        OpenResult.Opened(
                            object : FilesSession {
                                override val files = RemoteFiles(FileSource.of(handle))

                                override fun close() = handle.close()
                            },
                        )
                    }

                    is OpenResult.Failed -> {
                        result
                    }

                    is OpenResult.Stopped -> {
                        result
                    }
                }
        }
    }

    override fun release(owner: SshOwner) = connections.release(owner)

    override fun foreground() = connections.inForeground
}
