package dev.tasty.android.net

import uniffi.tasty_net.CancelHandle
import uniffi.tasty_net.ExecChannel
import uniffi.tasty_net.ExecEventRecord
import uniffi.tasty_net.TastyNet

/** Owned by the connection table until the surface, profile or foreground session ends. */
class TerminalHandle internal constructor(
    owner: SshOwner,
    profileId: String,
    private val port: TerminalPort,
    private val table: HandleTable,
) : SshHandle(owner, profileId),
    AutoCloseable {
    internal val shell: Boolean get() = port is ShellPort

    fun prepare() = port.prepare()

    fun read(): ByteArray? = port.read()

    fun send(bytes: ByteArray) = port.send(bytes)

    fun resize(
        cols: Int,
        rows: Int,
    ) = port.resize(cols, rows)

    override fun close() = table.close(this, CloseReason.Owner)

    override fun release() = closeEach(port::stop, port::close)
}

interface TerminalPort : AutoCloseable {
    fun prepare() = Unit

    fun read(): ByteArray?

    fun send(bytes: ByteArray)

    fun resize(
        cols: Int,
        rows: Int,
    )

    /** Wakes an outstanding read or write before closing the native handles. */
    fun stop()
}

sealed interface TerminalTarget {
    fun open(
        net: TastyNet,
        alias: String,
        profileId: String,
        cancel: CancelHandle,
    ): TerminalPort
}

data class ShellTarget(
    val cols: Int,
    val rows: Int,
) : TerminalTarget {
    override fun open(
        net: TastyNet,
        alias: String,
        profileId: String,
        cancel: CancelHandle,
    ): TerminalPort = ShellPort(net.sshShell(alias, cols.toUInt(), rows.toUInt(), cancel))
}

private class ShellPort(
    private val channel: ExecChannel,
) : TerminalPort {
    override fun read(): ByteArray? =
        when (val event = channel.next(null)) {
            is ExecEventRecord.Stdout -> event.bytes
            is ExecEventRecord.Stderr -> event.bytes
            is ExecEventRecord.Exit, null -> null
        }

    override fun send(bytes: ByteArray) = channel.writeStdin(bytes)

    override fun resize(
        cols: Int,
        rows: Int,
    ) = channel.resizePty(cols.toUInt(), rows.toUInt())

    override fun stop() = channel.forceClose()

    override fun close() = channel.close()
}
