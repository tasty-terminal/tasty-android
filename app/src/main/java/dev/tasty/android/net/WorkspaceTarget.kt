package dev.tasty.android.net

import dev.tasty.android.core.acceptsTerminal
import dev.tasty.android.core.keepsTerminal
import dev.tasty.android.core.terminalInput
import dev.tasty.android.core.terminalLossNotify
import dev.tasty.android.core.terminalOutput
import dev.tasty.android.core.terminalResize
import uniffi.tasty_net.AttachLink
import uniffi.tasty_net.AttachOptions
import uniffi.tasty_net.CancelHandle
import uniffi.tasty_net.FrameTag
import uniffi.tasty_net.LinkHolder
import uniffi.tasty_net.TastyNet

/** A workspace lease carries all surfaces, but only the selected terminal receives input. */
class WorkspaceTarget(
    private val instance: String,
    val workspace: UInt,
    val surface: UInt,
    val cols: Int,
    val rows: Int,
) : TerminalTarget {
    override fun open(
        net: TastyNet,
        alias: String,
        profileId: String,
        cancel: CancelHandle,
    ): TerminalPort {
        val options = AttachOptions(LinkHolder.DIALER, """{"target_workspace":$workspace}""", alias, profileId)
        return WorkspacePort(net.openSshAttach(alias, options, cancel), this)
    }

    fun verify(
        peer: String,
        payload: ByteArray,
    ) {
        require(instance.isNotEmpty() && peer == instance)
        require(acceptsTerminal(workspace, surface, payload))
    }
}

private class WorkspacePort(
    private val link: AttachLink,
    private val target: WorkspaceTarget,
) : TerminalPort {
    private val channel = link.ordered()

    // Do this after registration so closing the tab interrupts a stalled descriptor read.
    override fun prepare() {
        val first = channel.readFrame()
        require(first.tag == FrameTag.CONTROL)
        target.verify(link.peer().instanceId, first.payload)
        channel.writeFrame(FrameTag.CONTROL, terminalLossNotify())
        resize(target.cols, target.rows)
    }

    override fun read(): ByteArray? {
        while (true) {
            val frame = channel.readFrame()
            when (frame.tag) {
                FrameTag.DATA -> {
                    terminalOutput(target.surface, frame.payload)?.let { return it }
                }

                FrameTag.CONTROL -> {
                    if (!keepsTerminal(target.workspace, target.surface, frame.payload)) return null
                }

                FrameTag.DETACH -> {
                    return null
                }

                FrameTag.PING, FrameTag.MESH_DATA -> {
                    continue
                }
            }
        }
    }

    override fun send(bytes: ByteArray) {
        channel.writeFrame(FrameTag.DATA, terminalInput(target.surface, bytes))
    }

    override fun resize(
        cols: Int,
        rows: Int,
    ) {
        channel.writeFrame(FrameTag.CONTROL, terminalResize(target.surface, cols.toUInt(), rows.toUInt()))
    }

    override fun stop() = link.forceClose()

    override fun close() {
        channel.close()
        link.close()
    }
}
