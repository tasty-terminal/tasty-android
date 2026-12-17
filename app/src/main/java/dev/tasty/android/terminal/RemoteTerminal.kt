package dev.tasty.android.terminal

import dev.tasty.android.core.RemoteInput
import dev.tasty.android.core.TerminalSession
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.ShellTarget
import dev.tasty.android.net.SshCause
import dev.tasty.android.net.SshConnections
import dev.tasty.android.net.SshNotice
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.TerminalHandle
import dev.tasty.android.net.TerminalTarget
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** A tab owns the recipe. Each restart gets a new owner, queue, channel and grid. */
class RemoteTerminal(
    val connections: SshConnections,
    val profileId: String,
    val title: String,
    val target: (Int, Int) -> TerminalTarget = ::ShellTarget,
)

/** One reader and a serial writer. No network operation runs in a VT callback or on the UI thread. */
internal class TerminalStream(
    private val remote: RemoteTerminal,
    private val output: () -> Unit,
    private val connected: () -> Unit = {},
    private val ended: (Int?) -> Unit,
) : RemoteInput,
    SshOwner {
    private sealed interface Outgoing {
        class Bytes(
            val data: ByteArray,
        ) : Outgoing

        class Window(
            val cols: Int,
            val rows: Int,
        ) : Outgoing
    }

    // A VT callback can run under the terminal lock. Never block it or keep unbounded input.
    private val queue = Channel<Outgoing>(128)
    private val stopped = AtomicBoolean()

    @Volatile private var ready = false

    override fun onNotice(notice: SshNotice) {
        if (notice is SshNotice.Closed) stop()
    }

    override fun send(bytes: ByteArray): Boolean = ready && enqueue(Outgoing.Bytes(bytes))

    fun resize(
        cols: Int,
        rows: Int,
    ) {
        enqueue(Outgoing.Window(cols, rows))
    }

    private fun enqueue(item: Outgoing): Boolean {
        if (queue.trySend(item).isSuccess) return true
        stop()
        return false
    }

    fun stop() {
        if (stopped.compareAndSet(false, true)) {
            ready = false
            queue.cancel()
            CoroutineScope(Dispatchers.IO).launch { remote.connections.release(this@TerminalStream) }
        }
    }

    fun start(
        cols: Int,
        rows: Int,
    ): TerminalSession {
        val grid = TerminalSession.remote(cols.toUInt(), rows.toUInt(), this)
        CoroutineScope(Dispatchers.IO).launch {
            val error =
                try {
                    val attempt =
                        remote.connections.openTerminal(
                            this@TerminalStream,
                            remote.profileId,
                            remote.target(cols, rows),
                        )
                    when (val result = attempt.await()) {
                        is OpenResult.Opened -> {
                            result.value.use { exchange(it, grid) }
                        }

                        is OpenResult.Failed -> {
                            connectionMessage(
                                (result.failure as? OpenFailure.Ssh)?.cause,
                                R.string.conn_failed,
                            )
                        }

                        is OpenResult.Stopped -> {
                            R.string.remote_term_ended
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (stopped.get()) R.string.remote_term_ended else R.string.conn_failed
                } finally {
                    stop()
                }
            ended(error)
        }
        return grid
    }

    private suspend fun exchange(
        handle: TerminalHandle,
        grid: TerminalSession,
    ): Int? =
        coroutineScope {
            if (stopped.get()) return@coroutineScope R.string.remote_term_ended
            handle.prepare()
            if (stopped.get()) return@coroutineScope R.string.remote_term_ended
            ready = true
            connected()
            val writer =
                launch {
                    try {
                        for (item in queue) {
                            when (item) {
                                is Outgoing.Bytes -> handle.send(item.data)
                                is Outgoing.Window -> handle.resize(item.cols, item.rows)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        handle.close()
                    }
                }
            try {
                while (!stopped.get()) {
                    val data = handle.read()
                    if (data == null) {
                        if (!stopped.get() && handle.closedFor == null && handle.shell) return@coroutineScope null
                        break
                    }
                    if (stopped.get()) break
                    grid.receive(data)
                    output()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The handle can wake a blocked read before the foreground notice arrives.
                return@coroutineScope R.string.remote_term_ended
            } finally {
                ready = false
                writer.cancel()
                handle.close()
            }
            R.string.remote_term_ended
        }
}

internal fun connectionMessage(
    cause: SshCause?,
    fallback: Int,
): Int =
    when (cause) {
        is SshCause.AuthFailed -> R.string.conn_auth_failed

        is SshCause.HostKeyRefused -> R.string.conn_host_key_rejected

        is SshCause.HostKeyUnknown -> R.string.conn_host_key_unknown

        is SshCause.LocalNetworkDenied -> R.string.conn_local_denied

        is SshCause.LocalNetworkBlocked -> R.string.conn_local_blocked

        is SshCause.RemoteNotRunning, is SshCause.RemoteNotListening -> R.string.remote_ws_offline

        SshCause.Cancelled, SshCause.Closed, is SshCause.UserRequired, is SshCause.SshConfigProblem,
        is SshCause.SessionRequestFailed, is SshCause.ConnectFailed, is SshCause.RemoteExited,
        is SshCause.RemoteAnswerUnreadable, is SshCause.DiscoveryTimedOut, is SshCause.DiscoveryConnectFailed,
        is SshCause.TunnelFailed, is SshCause.TargetMismatch, is SshCause.ChannelRefused,
        is SshCause.PeerBrokeProtocol, is SshCause.PeerRejected, is SshCause.PeerUnverified,
        is SshCause.AppError, null,
        -> fallback
    }
