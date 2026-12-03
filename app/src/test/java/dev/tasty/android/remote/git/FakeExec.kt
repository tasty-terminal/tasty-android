package dev.tasty.android.remote.git

import dev.tasty.android.net.AppStopReason
import dev.tasty.android.net.ExecRead
import uniffi.tasty_net.ExecEventRecord
import uniffi.tasty_net.ExitRecord
import java.time.Duration

/** A command that gives [reads] in order; it records the app's stops and its close. */
internal class FakeExec(
    reads: List<ExecRead>,
) : ExecSource {
    private val left = ArrayDeque(reads)
    val stops = mutableListOf<AppStopReason>()
    var closes = 0
        private set

    override fun next(timeout: Duration?): ExecRead {
        check(closes == 0) { "read after close" }
        return left.removeFirstOrNull() ?: error("read past the end")
    }

    override fun stop(reason: AppStopReason) {
        stops += reason
    }

    override val appStop: AppStopReason? get() = stops.firstOrNull()

    override fun close() {
        closes++
    }

    companion object {
        fun out(bytes: ByteArray): ExecRead = ExecRead.Event(ExecEventRecord.Stdout(bytes))

        fun out(text: String): ExecRead = out(text.toByteArray())

        fun err(text: String): ExecRead = ExecRead.Event(ExecEventRecord.Stderr(text.toByteArray()))

        fun err(bytes: ByteArray): ExecRead = ExecRead.Event(ExecEventRecord.Stderr(bytes))

        fun exit(code: Int): ExecRead = ExecRead.Event(ExecEventRecord.Exit(ExitRecord.Code(code.toUInt())))

        /** A command that wrote [stdout] and [stderr] and exited with [code]. */
        fun ran(
            stdout: ByteArray,
            code: Int = 0,
            stderr: ByteArray = ByteArray(0),
        ): FakeExec = FakeExec(listOfNotNull(out(stdout), stderr.takeIf { it.isNotEmpty() }?.let(::err), exit(code)))
    }
}
