package dev.tasty.android.remote.git

import androidx.annotation.WorkerThread
import dev.tasty.android.net.AppStopReason
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.ExecEnd
import dev.tasty.android.net.ExecHandle
import dev.tasty.android.net.ExecRead
import uniffi.tasty_net.ExecEventRecord
import uniffi.tasty_net.ExecFailure
import uniffi.tasty_net.ExecStreamKind
import java.io.ByteArrayOutputStream
import java.time.Duration

/** The part of a running command the reader uses; [ExecHandle] is the real one. */
interface ExecSource {
    fun next(timeout: Duration?): ExecRead

    fun stop(reason: AppStopReason)

    val appStop: AppStopReason?

    fun close()

    companion object {
        fun of(handle: ExecHandle): ExecSource =
            object : ExecSource {
                override fun next(timeout: Duration?) = handle.next(timeout)

                override fun stop(reason: AppStopReason) = handle.stop(reason)

                override val appStop: AppStopReason? get() = handle.appStop

                override fun close() = handle.close()
            }
    }
}

/**
 * A finished command as Git and the shell left it: the bytes of stdout and stderr as they came
 * (up to the limits), and how it ended. Nothing is decoded here, so a shell that changed the
 * output can be told from a reader's fault.
 */
data class RunOutput(
    val stdout: ByteArray,
    val stderr: ByteArray,
    /** How the library said it ended; null when the app closed the handle first ([closed]). */
    val end: ExecEnd?,
    /** Why the app stopped it, if it did. */
    val appStop: AppStopReason?,
    /** Why the app closed the handle before the end, if it did (the background, the network). */
    val closed: CloseReason?,
    /**
     * stdout passed the display limit: [stdout] holds the first part, and the app stopped the
     * command, or the library ended it as more came than it keeps unread.
     */
    val stdoutCut: Boolean,
    /** stderr passed [CommandKind.STDERR_LIMIT]; the rest was not kept. */
    val stderrCut: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is RunOutput &&
            stdout.contentEquals(other.stdout) &&
            stderr.contentEquals(other.stderr) &&
            end == other.end &&
            appStop == other.appStop &&
            closed == other.closed &&
            stdoutCut == other.stdoutCut &&
            stderrCut == other.stderrCut

    override fun hashCode(): Int = stdout.contentHashCode() * 31 + stderr.contentHashCode()
}

/** Whether [failure] is the library's end of a command whose stdout waited unread past its buffer. */
internal fun stdoutOverran(failure: ExecFailure): Boolean =
    failure is ExecFailure.OutputLimitExceeded && failure.stream == ExecStreamKind.STDOUT

/** Reads a command to its end. */
object GitRun {
    /** How long one read waits before it looks again; the command goes on meanwhile. */
    private val POLL: Duration = Duration.ofSeconds(1)

    /**
     * Reads [source] until it ends, keeping at most [displayLimit] bytes of stdout and
     * [stderrLimit] of stderr. Reading goes on all the time, so the library's buffer does not
     * fill. Once stdout passes the display limit the command is stopped with
     * [AppStopReason.DisplayLimit] and its end is still read; stderr past its limit is dropped
     * without a stop. The handle is closed before this returns.
     *
     * The library ends a command whose stdout waits unread past its buffer, which is larger than
     * any display limit: so much came that the limit is passed, and what was read is the first part.
     */
    @WorkerThread
    fun collect(
        source: ExecSource,
        displayLimit: Int,
        stderrLimit: Int = CommandKind.STDERR_LIMIT,
    ): RunOutput {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        var outCut = false
        var errCut = false
        var end: ExecEnd? = null
        var closed: CloseReason? = null
        try {
            loop@ while (true) {
                when (val read = source.next(POLL)) {
                    ExecRead.Waiting -> {
                        continue@loop
                    }

                    is ExecRead.Closed -> {
                        closed = read.reason
                        break@loop
                    }

                    is ExecRead.Failed -> {
                        end = ExecEnd.Failed(read.failure)
                        if (stdoutOverran(read.failure) && out.size() > 0) outCut = true
                        break@loop
                    }

                    is ExecRead.Event -> {
                        when (val event = read.event) {
                            is ExecEventRecord.Stdout -> {
                                if (outCut) continue@loop
                                val room = displayLimit - out.size()
                                if (event.bytes.size > room) {
                                    out.write(event.bytes, 0, room.coerceAtLeast(0))
                                    outCut = true
                                    source.stop(AppStopReason.DisplayLimit)
                                } else {
                                    out.write(event.bytes)
                                }
                            }

                            is ExecEventRecord.Stderr -> {
                                val room = stderrLimit - err.size()
                                if (event.bytes.size > room) {
                                    err.write(event.bytes, 0, room.coerceAtLeast(0))
                                    errCut = true
                                } else {
                                    err.write(event.bytes)
                                }
                            }

                            is ExecEventRecord.Exit -> {
                                end = ExecEnd.Exit(event.status)
                                break@loop
                            }
                        }
                    }
                }
            }
        } finally {
            source.close()
        }
        return RunOutput(out.toByteArray(), err.toByteArray(), end, source.appStop, closed, outCut, errCut)
    }
}
