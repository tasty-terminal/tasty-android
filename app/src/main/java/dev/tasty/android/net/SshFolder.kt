package dev.tasty.android.net

import android.content.Context
import androidx.annotation.WorkerThread
import dev.tasty.android.core.FileChange
import dev.tasty.android.core.SshConfigRead
import dev.tasty.android.core.SshConfigWritten
import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshHostBlock
import dev.tasty.android.core.SshUserBlock
import dev.tasty.android.core.sshConfigAddHost
import dev.tasty.android.core.sshConfigHosts
import dev.tasty.android.core.sshConfigRead
import dev.tasty.android.core.sshConfigReplace
import dev.tasty.android.core.sshConfigSetUser
import dev.tasty.android.core.sshConfigUserBlock
import dev.tasty.android.core.sshConfigWrite
import dev.tasty.android.core.sshFolderPrepare
import dev.tasty.android.core.sshPublicKeyRead
import dev.tasty.android.core.sshPublicKeyRemove
import dev.tasty.android.core.sshPublicKeyWrite
import java.io.File

/**
 * The app's SSH folder [dir], which the embedded SSH backend reads as `~/.ssh`: `config` and
 * `known_hosts` in the OpenSSH formats, and one public key file `<name>.pub` for each key in the
 * [KeyVault] (same name). No private key is ever written here.
 *
 * The folder is created private to the app (0700). [prepare] creates `config` and `known_hosts`
 * where they are missing and does not change existing files; it checks that each of the two is
 * a regular file, not a link, with the permissions 0600. Each write replaces the whole file with
 * a new private file (0600), so a reader sees the old or the new content, also after a power
 * loss. The permissions of a `.pub` file are not checked when it is read.
 *
 * The app does not check `config`: pasted text is stored as it is, and the SSH library checks it
 * and reports what it refuses. The app reads it only to list its plain `Host` aliases ([hosts])
 * and for its own two edits ([addHost], [setUser]).
 *
 * The screens change `config` only through [replaceConfig], [addHost] and [setUser]: each takes
 * the bytes the screen read with [readConfig] and publishes only when the file still holds them,
 * or throws [SshFileException.Changed]. Each publish raises the config generation, which
 * [readConfig] gives with the bytes, so a result found for one generation (a diagnosis) is not
 * taken for another. The generation counts within the process only.
 *
 * Before each call the folder is checked: when it exists it must be a real folder, not a link,
 * with the permissions 0700. [prepare] also checks `config` and `known_hosts`: regular files, not
 * links, 0600. An entry that fails is reported with [SshFileException.Unsafe] and left as it is.
 *
 * The calls read and write files, so they must not run on the UI thread. They throw
 * [SshFileException] when a name or line is refused, an entry is unsafe or a file call fails.
 */
class SshFolder(
    val dir: File,
) {
    /** The OpenSSH client configuration. */
    val configFile: File get() = File(dir, CONFIG)

    /** The known host keys. */
    val knownHostsFile: File get() = File(dir, KNOWN_HOSTS)

    /** The public key file of the key [name]. */
    fun publicKeyFile(name: String): File = File(dir, "$name.pub")

    /**
     * Creates the folder when missing, and an empty `config` and `known_hosts` where there is
     * none. Existing files are not changed.
     */
    @WorkerThread
    fun prepare() = sshFolderPrepare(dir.absolutePath)

    /**
     * Replaces `config` with [text], byte for byte, whatever it holds. For setting the folder up;
     * the screens use [replaceConfig], which does not lose a change made meanwhile.
     */
    @WorkerThread
    fun writeConfig(text: ByteArray) = sshConfigWrite(dir.absolutePath, text)

    /** The bytes of `config` (empty when it is missing) and their config generation. */
    @WorkerThread
    fun readConfig(): SshConfigRead = sshConfigRead(dir.absolutePath)

    /**
     * Replaces `config` with [text] when it still holds [expected]; the same bytes are
     * [FileChange.Unchanged].
     *
     * @throws SshFileException.Changed when the file no longer holds [expected].
     */
    @WorkerThread
    fun replaceConfig(
        expected: ByteArray,
        text: ByteArray,
    ): SshConfigWritten = sshConfigReplace(dir.absolutePath, expected, text)

    /**
     * Puts a `Host` block for [block] before the first `Host` or `Match` line, or at the end.
     * [FileChange.Unchanged] when a `Host` line of exactly that alias is already there, whatever
     * [expected] is, so a retry after a publish does not add it twice.
     *
     * @throws SshFileException.Changed when the block is missing and the file no longer holds
     *   [expected].
     * @throws SshFileException.InvalidContent when the alias or a value is refused or the file is
     *   not UTF-8 text.
     */
    @WorkerThread
    fun addHost(
        expected: ByteArray,
        block: SshHostBlock,
    ): SshConfigWritten = sshConfigAddHost(dir.absolutePath, expected, block)

    /**
     * Puts `User [user]` right after the only `Host` line of exactly [alias]. [FileChange.Unchanged]
     * when the block already gives that user.
     *
     * @throws SshFileException.Changed when the file no longer holds [expected].
     * @throws SshFileException.NotEditable when there is no single such block or it gives another
     *   user.
     * @throws SshFileException.InvalidContent when the user is refused.
     */
    @WorkerThread
    fun setUser(
        expected: ByteArray,
        alias: String,
        user: String,
    ): SshConfigWritten = sshConfigSetUser(dir.absolutePath, expected, alias, user)

    /**
     * Replaces the public key file of [name] with [line] and a line break. The line is one line:
     * not empty, no control character.
     */
    @WorkerThread
    fun writePublicKey(
        name: String,
        line: String,
    ) = sshPublicKeyWrite(dir.absolutePath, name, line)

    /**
     * The public key line of [name] without its line break, or null when it has no file. A file
     * larger than the limit (16 KiB) throws [SshFileException.TooLarge]. Within the limit, a file
     * that is not exactly one line and one `\n` (no line break, `\r\n`, `\r`, more lines, not
     * UTF-8) throws [SshFileException.InvalidContent].
     */
    @WorkerThread
    fun readPublicKey(name: String): String? = sshPublicKeyRead(dir.absolutePath, name)

    /** Removes the public key file of [name]; [FileChange.Unchanged] when there is none. */
    @WorkerThread
    fun removePublicKey(name: String): FileChange = sshPublicKeyRemove(dir.absolutePath, name)

    companion object {
        /** The folder under [Context.getNoBackupFilesDir] that holds the SSH files. */
        const val DIR_NAME = "ssh"

        /** The file name of the OpenSSH client configuration. */
        const val CONFIG = "config"

        /** The file name of the known host keys. */
        const val KNOWN_HOSTS = "known_hosts"

        /**
         * The SSH folder of this app install, under the no-backup files folder like the wrapped
         * keys, so the trust records in `known_hosts` are never part of a cloud backup or a
         * device transfer.
         */
        fun forApp(context: Context): SshFolder = SshFolder(File(context.noBackupFilesDir, DIR_NAME))

        /**
         * The aliases of the `Host` lines of [text] whose only pattern is a plain alias, in text
         * order, each once: the hosts a profile can be made for.
         */
        fun hosts(text: ByteArray): List<String> = sshConfigHosts(text)

        /** The `Host` block of exactly [alias] in [text], as [setUser] sees it. */
        fun userBlock(
            text: ByteArray,
            alias: String,
        ): SshUserBlock = sshConfigUserBlock(text, alias)
    }
}
