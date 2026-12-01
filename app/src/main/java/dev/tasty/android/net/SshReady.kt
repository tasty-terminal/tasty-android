package dev.tasty.android.net

import androidx.annotation.WorkerThread
import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.sshHomePrepare

/**
 * The step before the first SSH connection of the process: every call that opens one (the SSH
 * reads and the remote Tasty list, which are still to come) is to go through [prepare] first; no
 * app code opens one yet. Making the [NetworkEntry] passes the paths only, so the device key and
 * the trust store do not depend on the state of the SSH files; this step makes and checks them.
 */
object SshReady {
    /**
     * Makes the SSH home of [entry] private to the app (0700) when missing, and prepares its SSH
     * folder ([SshFolder.prepare]: the folder 0700, `config` and `known_hosts` 0600). Entries
     * that are links, of another kind or not private are refused and left as they are. It can be
     * called again; existing files are not changed.
     *
     * @throws SshFileException with [SshFileException.Unsafe] for such an entry, or when a file
     *   call fails.
     */
    @WorkerThread
    fun prepare(entry: NetworkEntry) {
        sshHomePrepare(entry.sshHome.absolutePath)
        entry.sshFolder.prepare()
    }
}
