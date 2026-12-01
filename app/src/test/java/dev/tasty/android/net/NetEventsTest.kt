package dev.tasty.android.net

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.ConnectionRecord
import uniffi.tasty_net.NetEvent
import uniffi.tasty_net.SshBackendKindRecord
import uniffi.tasty_net.SshSessionCauseKind
import uniffi.tasty_net.SshSessionCauseRecord
import uniffi.tasty_net.SshSessionEventRecord
import uniffi.tasty_net.SshSessionHandlesRecord
import uniffi.tasty_net.SshSessionRecord
import uniffi.tasty_net.SshSessionStateKind
import java.time.Duration
import kotlin.coroutines.CoroutineContext

/** The event pump with a fake stream and fake snapshots, one batch at a time on the test thread. */
class NetEventsTest {
    private class Source : NetEvents.EventSource {
        val queued = ArrayDeque<NetEvent>()

        @Volatile var sessionList: List<SshSessionRecord> = emptyList()

        @Volatile var sessionReads = 0

        @Volatile var connectionReads = 0

        @Volatile var connectionList: List<ConnectionRecord> = emptyList()

        /** Called at the start of each wait for an event. */
        var onNext: () -> Unit = {}

        /** With nothing queued it waits a little, as the real stream waits for its timeout. */
        override fun next(timeout: Duration): NetEvent? =
            onNext().let { synchronized(queued) { queued.removeFirstOrNull() } } ?: run {
                Thread.sleep(timeout.toMillis().coerceAtMost(10))
                null
            }

        override fun sessions(): List<SshSessionRecord> {
            sessionReads++
            return sessionList
        }

        override fun connections(): List<ConnectionRecord> {
            connectionReads++
            return connectionList
        }

        @Volatile var closes = 0

        override fun close() {
            closes++
        }
    }

    private val source = Source()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val events = NetEvents(source, scope)

    @After
    fun stopScope() {
        scope.cancel()
    }

    private fun handles(sftp: UInt) = SshSessionHandlesRecord(0u, 0u, sftp, 0u)

    private fun session(
        state: SshSessionStateKind,
        sftp: UInt,
    ) = SshSessionRecord(
        1u,
        SshBackendKindRecord.EMBEDDED,
        "box",
        22u,
        "me",
        handles(sftp),
        state,
        if (state == SshSessionStateKind.CLOSED) {
            SshSessionCauseRecord(SshSessionCauseKind.Released, "closed", "closed", true)
        } else {
            null
        },
    )

    @Test
    fun theListIsReplacedFromTheSnapshot() {
        val open = session(SshSessionStateKind.OPEN, 1u)
        source.sessionList = listOf(open)
        // The event says nothing the list takes: the snapshot is the list.
        source.queued += NetEvent.SshSession(SshSessionEventRecord.Other)
        assertTrue(events.pumpOnce(Duration.ZERO))
        assertEquals(listOf(open), events.sessions.value)
        assertEquals(0, source.connectionReads)
    }

    @Test
    fun anOlderHandlesChangedDoesNotRevertAClosedSession() {
        val closed = session(SshSessionStateKind.CLOSED, 0u)
        source.sessionList = listOf(closed)
        // A handle count from before the close comes after the close.
        source.queued += NetEvent.SshSession(SshSessionEventRecord.Closed(1u, closed.cause!!))
        source.queued += NetEvent.SshSession(SshSessionEventRecord.HandlesChanged(1u, handles(1u)))
        assertTrue(events.pumpOnce(Duration.ZERO))
        assertEquals(listOf(closed), events.sessions.value)
        // The two events shared one read.
        assertEquals(1, source.sessionReads)
    }

    @Test
    fun connectionEventsReadTheConnectionList() {
        source.queued += NetEvent.Lagged(3u)
        source.queued += NetEvent.Removed(2u)
        assertTrue(events.pumpOnce(Duration.ZERO))
        assertEquals(1, source.connectionReads)
        assertEquals(0, source.sessionReads)
        // No event, no read.
        assertFalse(events.pumpOnce(Duration.ZERO))
        assertEquals(1, source.connectionReads)
    }

    @Test
    fun theConnectionListIsTheSnapshot() {
        // The pump never looks into a record, so a list that holds no real one stands in for it.
        @Suppress("UNCHECKED_CAST")
        val list = listOf<Any?>(null) as List<ConnectionRecord>
        source.connectionList = list
        source.queued += NetEvent.Removed(2u)
        assertTrue(events.pumpOnce(Duration.ZERO))
        assertSame(list, events.connections.value)
    }

    @Test
    fun theStartReadsBothLists() {
        val open = session(SshSessionStateKind.OPEN, 0u)
        source.sessionList = listOf(open)
        val pumping = NetEvents(source, CoroutineScope(Dispatchers.IO))
        val job = pumping.start()
        try {
            val end = System.nanoTime() + Duration.ofSeconds(5).toNanos()
            while (source.connectionReads == 0 && System.nanoTime() < end) Thread.sleep(10)
            assertEquals(listOf(open), pumping.sessions.value)
            assertEquals(1, source.connectionReads)
            assertTrue(job === pumping.start())
        } finally {
            job.cancel()
        }
    }

    @Test
    fun aPumpThatEndsAfterItRanClosesItsStream() {
        val held = HeldDispatcher()
        val job = NetEvents(source, CoroutineScope(held)).start()
        // The loop's first wait ends the job: the body ran, then left its loop.
        source.onNext = { job.cancel() }
        held.runAll()
        assertEquals(1, source.sessionReads)
        assertTrue(job.isCompleted)
        assertEquals(1, source.closes)
    }

    @Test
    fun aPumpCancelledBeforeItsBodyRanClosesItsStream() {
        val held = HeldDispatcher()
        val job = NetEvents(source, CoroutineScope(held)).start()
        job.cancel()
        held.runAll()
        assertTrue(job.isCompleted)
        assertEquals(0, source.sessionReads)
        assertEquals(1, source.closes)
    }

    /** Runs what was dispatched only when the test asks, on the test thread. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            tasks.addLast(block)
        }

        fun runAll() {
            while (true) (tasks.removeFirstOrNull() ?: return).run()
        }
    }
}
