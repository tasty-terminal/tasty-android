package dev.tasty.android.net

import android.content.Context
import androidx.annotation.WorkerThread
import dev.tasty.android.core.SshProfile
import kotlinx.coroutines.runBlocking
import uniffi.tasty_net.CancelHandle
import uniffi.tasty_net.ExecChannel
import uniffi.tasty_net.ExecEventRecord
import uniffi.tasty_net.ExecOptionsInput
import uniffi.tasty_net.ExitRecord
import uniffi.tasty_net.RequestChannel
import uniffi.tasty_net.RequestOptions
import uniffi.tasty_net.SftpEntryRecord
import uniffi.tasty_net.SftpMetadataRecord
import uniffi.tasty_net.SftpReader
import uniffi.tasty_net.SftpSession
import uniffi.tasty_net.SshInspectionRecord
import uniffi.tasty_net.SshPurposeInput
import java.time.Duration

/**
 * The real [SshOpenBackend]: the app's [NetworkEntry], its [SshTargets] over the app's key vault
 * and profile store, and the library's SSH calls. It holds no rule of its own; the rules are in
 * [SshConnections], which is the only caller.
 *
 * The entry is taken on the first call that needs it ([prepare], or [inspect] before any attempt),
 * on that call's worker thread, never the UI thread; tests give an entry of their own. Until then
 * there is no registration, so [currentStamp] is null and [forget] has nothing to remove.
 */
class SshOpenBackendNet internal constructor(
    private val openEntry: () -> NetworkEntry,
    private val vault: KeyVault,
    private val profiles: SshProfiles,
) : SshOpenBackend {
    /** Over the app's entry ([NetworkEntry.forApp]), key vault and [profiles], the app's profile store. */
    constructor(
        context: Context,
        profiles: SshProfiles,
    ) : this(appEntry(context.applicationContext), KeyVault.forApp(context), profiles)

    private class Ready(
        val entry: NetworkEntry,
        val targets: SshTargets,
    )

    @Volatile private var ready: Ready? = null

    /** The entry and the targets; the first call opens the app's entry. */
    @WorkerThread
    private fun ready(): Ready =
        ready ?: synchronized(this) {
            ready ?: openEntry().let { entry ->
                Ready(entry, SshTargets(entry.net, vault, profiles)).also { ready = it }
            }
        }

    private fun net() = ready().entry.net

    /**
     * Closes the registrations it made and stops following the key vault ([SshTargets.close]);
     * the entry stays its opener's. The app keeps its backend for the process; a test that makes
     * one over a folder of its own closes it.
     */
    internal fun close() {
        synchronized(this) { ready }?.targets?.close()
    }

    @WorkerThread
    override fun prepare() = SshReady.prepare(ready().entry)

    @WorkerThread
    override fun profile(id: String): SshProfile? = profiles.get(id)

    @WorkerThread
    override fun ensure(
        profile: SshProfile,
        passphrase: (keyName: String) -> CharArray?,
    ): Registered = ready().targets.ensure(profile, passphrase)

    override fun currentStamp(profileId: String): RegistrationStamp? = ready?.targets?.currentStamp(profileId)

    override fun forget(profileId: String): Boolean = ready?.targets?.forget(profileId) ?: false

    override fun newCancel(): CancelToken = Token(CancelHandle())

    @WorkerThread
    override fun openTerminal(
        alias: String,
        profileId: String,
        target: TerminalTarget,
        cancel: CancelToken,
    ): TerminalPort = target.open(net(), alias, profileId, (cancel as Token).handle)

    @WorkerThread
    override fun openSftp(
        alias: String,
        cancel: CancelToken,
    ): SftpPort = Session(net().sftp(alias, (cancel as Token).handle))

    @WorkerThread
    override fun openExec(
        alias: String,
        command: String,
        closeStdin: Boolean,
        cancel: CancelToken,
    ): ExecPort {
        val options = ExecOptionsInput(env = emptyList(), closeStdin = closeStdin, deadline = null)
        return Channel(net().sshExec(alias, command, options, (cancel as Token).handle))
    }

    @WorkerThread
    override fun openRequest(
        alias: String,
        name: String,
        peerName: String,
        cancel: CancelToken,
    ): RequestPort =
        LibraryRequestPort(
            net().openSshRequest(alias, RequestOptions(name = name, peerName = peerName), (cancel as Token).handle),
        )

    @WorkerThread
    override fun inspect(
        alias: String?,
        purpose: SshPurposeInput,
    ): SshInspectionRecord = net().sshInspect(alias, purpose)

    override fun toString(): String = "SshOpenBackendNet"

    private companion object {
        fun appEntry(context: Context): () -> NetworkEntry = { runBlocking { NetworkEntry.forApp(context) } }
    }

    private class Token(
        val handle: CancelHandle,
    ) : CancelToken {
        override fun cancel() = handle.cancel()

        override fun close() = handle.close()
    }

    private class Session(
        private val session: SftpSession,
    ) : SftpPort {
        override fun canonicalize(path: String): String = session.canonicalize(path)

        override fun list(path: String): List<SftpEntryRecord> = session.list(path)

        override fun stat(path: String): SftpMetadataRecord = session.stat(path)

        override fun lstat(path: String): SftpMetadataRecord = session.lstat(path)

        override fun readLink(path: String): String = session.readLink(path)

        override fun readAll(
            path: String,
            limit: ULong,
        ): ByteArray = session.readAll(path, limit)

        override fun readAt(
            path: String,
            offset: ULong,
            len: ULong,
        ): ByteArray = session.readAt(path, offset, len)

        override fun openRead(path: String): ReaderPort = Reader(session.openRead(path))

        override fun forceClose() = session.forceClose()

        override fun close() = session.close()
    }

    private class Reader(
        private val reader: SftpReader,
    ) : ReaderPort {
        override fun read(maxLen: ULong): ByteArray = reader.read(maxLen)

        override fun readAt(
            offset: ULong,
            len: ULong,
        ): ByteArray = reader.readAt(offset, len)

        override fun metadata(): SftpMetadataRecord = reader.metadata()

        override fun forceClose() = reader.forceClose()

        override fun close() = reader.close()
    }

    private class Channel(
        private val channel: ExecChannel,
    ) : ExecPort {
        override fun next(timeout: Duration?): ExecEventRecord? = channel.next(timeout)

        override fun wait(timeout: Duration?): ExitRecord? = channel.wait(timeout)

        override fun writeStdin(bytes: ByteArray) = channel.writeStdin(bytes)

        override fun closeStdin() = channel.closeStdin()

        override fun forceClose() = channel.forceClose()

        override fun close() = channel.close()
    }
}

/** A [RequestPort] over the library's [RequestChannel]. */
internal class LibraryRequestPort(
    private val channel: RequestChannel,
) : RequestPort {
    override fun instanceId(): String = channel.peer().instanceId

    override fun hasCap(name: String): Boolean = channel.hasCap(name)

    override fun call(
        method: String,
        paramsJson: String,
        timeout: Duration,
    ): String = channel.call(method, paramsJson, timeout)

    override fun finish() = channel.finish()

    override fun close() = channel.close()
}
