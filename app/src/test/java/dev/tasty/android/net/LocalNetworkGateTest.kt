package dev.tasty.android.net

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.SettingEntry
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** The local network gate with a fake permission, a fake requester and the checks on threads of their own. */
class LocalNetworkGateTest {
    private class FakePermission(
        @Volatile var required: Boolean = true,
        @Volatile var granted: Boolean = false,
    ) : LocalNetworkPermission {
        @Volatile var throwing: Throwable? = null

        override fun required(): Boolean {
            throwing?.let { throw it }
            return required
        }

        override fun granted(): Boolean = granted
    }

    /** Records the generations it is asked for. */
    private class FakeRequester : LocalNetworkRequester {
        val asked = LinkedBlockingQueue<Long>()

        @Volatile var throwing = false

        override fun request(generation: Long) {
            if (throwing) throw IllegalStateException("no activity result launcher")
            asked.put(generation)
        }

        fun next(): Long = checkNotNull(asked.poll(5, TimeUnit.SECONDS)) { "no request" }
    }

    private class FakeClock : SshPromptBroker.Clock {
        val now = AtomicLong(0)

        override fun nanoTime(): Long = now.get()
    }

    /** The main thread stands in as a direct executor: the requester runs on the checking thread. */
    private val direct = Executor { it.run() }
    private val threads = Executors.newCachedThreadPool()
    private val permission = FakePermission()
    private val requester = FakeRequester()
    private val clock = FakeClock()
    private val gate = LocalNetworkGate(permission, direct, clock)

    @After
    fun stopThreads() {
        threads.shutdownNow()
    }

    private fun check(): Future<Boolean> = threads.submit<Boolean> { gate.allow("box", "192.168.0.2") }

    /** The foreground, and an attempt that holds the turn. */
    private fun foreground() {
        gate.follow(AppEvent.Foreground(1))
        gate.beginTurn()
    }

    private fun Future<Boolean>.answer(): Boolean = get(5, TimeUnit.SECONDS)

    /** Waits until [gate] counted [count] checks that began to wait for an answer, by the count, not by time. */
    private fun joined(
        count: Long,
        gate: LocalNetworkGate = this.gate,
    ) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (gate.joins < count) {
            check(System.nanoTime() < end) { "no check joined" }
            Thread.sleep(1)
        }
    }

    @Test
    fun withoutThePermissionRuleEveryCheckIsYes() {
        permission.required = false
        // Not even the background or a missing requester asks.
        assertTrue(gate.allow("box", null))
        assertTrue(requester.asked.isEmpty())
    }

    @Test
    fun aHeldPermissionIsYesWithoutAsking() {
        permission.granted = true
        assertTrue(gate.allow("box.local", null))
        assertEquals(0, gate.latestGeneration)
    }

    @Test
    fun inTheBackgroundOrWithoutARequesterTheCheckIsNo() {
        gate.attach(requester)
        // The gate starts in the background, until the hub tells the foreground.
        assertFalse(gate.allow("box", "10.0.2.2"))
        foreground()
        gate.detach(requester)
        assertFalse(gate.allow("box", "10.0.2.2"))
        assertTrue(requester.asked.isEmpty())
        assertEquals(0, gate.latestGeneration)
    }

    @Test
    fun anActivityResultCarriesItsGeneration() {
        gate.attach(requester)
        foreground()
        val first = check()
        val generation = requester.next()
        assertEquals(1, generation)
        joined(1)
        // An answer of another generation ends nothing.
        gate.onRequestResult(generation + 1, true)
        assertEquals(generation, gate.openGeneration)
        assertFalse(first.isDone)
        gate.onRequestResult(generation, true)
        assertTrue(first.answer())
    }

    @Test
    fun checksThatComeTogetherShareOneRequest() {
        gate.attach(requester)
        foreground()
        val one = check()
        val generation = requester.next()
        val two = check()
        // Both wait for the one open request.
        joined(2)
        assertEquals(generation, gate.openGeneration)
        assertTrue(requester.asked.isEmpty())
        gate.onRequestResult(generation, false)
        assertFalse(one.answer())
        assertFalse(two.answer())
        assertEquals(1, gate.latestGeneration)
    }

    @Test
    fun aLateResultDoesNotEndANewerRequest() {
        gate.attach(requester)
        foreground()
        val first = check()
        val old = requester.next()
        // The attempt that held the turn ended: its wait ends with no.
        gate.endTurn()
        assertFalse(first.answer())
        // The first check may have ended before it began to wait: counted from here.
        val before = gate.joins
        gate.beginTurn()
        val second = check()
        val new = requester.next()
        assertEquals(old + 1, new)
        // The answer of the first request comes late: the second request stays open.
        joined(before + 1)
        gate.onRequestResult(old, true)
        assertEquals(new, gate.openGeneration)
        assertFalse(second.isDone)
        gate.onRequestResult(new, true)
        assertTrue(second.answer())
    }

    @Test
    fun waitersEndWhenTheTurnEnds() {
        gate.attach(requester)
        foreground()
        val waits = listOf(check(), check())
        requester.next()
        // Both joined the request before the turn ends.
        joined(2)
        gate.endTurn()
        assertEquals(listOf(false, false), waits.map { it.answer() })
    }

    @Test
    fun theBackgroundAndADetachEndTheWait() {
        gate.attach(requester)
        foreground()
        val first = check()
        requester.next()
        gate.follow(AppEvent.Background(2))
        assertFalse(first.answer())
        // Still in the background: no request.
        assertFalse(gate.allow("box", null))
        gate.follow(AppEvent.Foreground(3))
        val second = check()
        requester.next()
        gate.detach(requester)
        assertFalse(second.answer())
        // A detach of another requester ends nothing.
        gate.attach(requester)
        // The earlier checks may have ended before they began to wait: counted from here.
        val before = gate.joins
        val third = check()
        val generation = requester.next()
        joined(before + 1)
        gate.detach(FakeRequester())
        assertEquals(generation, gate.openGeneration)
        assertFalse(third.isDone)
        gate.endTurn()
        assertFalse(third.answer())
    }

    @Test
    fun aRequestHandedOnIsAnsweredThroughTheNextRequester() {
        gate.timeout = Duration.ofSeconds(10)
        gate.attach(requester)
        foreground()
        val first = check()
        val generation = requester.next()
        joined(1)
        gate.handOver(requester)
        assertEquals(generation, gate.openGeneration)
        // A check that comes meanwhile joins the same request.
        val second = check()
        joined(2)
        val next = FakeRequester()
        gate.attach(next)
        assertEquals(generation, gate.openGeneration)
        assertTrue(next.asked.isEmpty())
        assertFalse(first.isDone)
        // The system hands the answer to the new activity with the generation it kept.
        gate.onRequestResult(generation, true)
        assertTrue(first.answer())
        assertTrue(second.answer())
    }

    @Test
    fun aRequestHandedOnKeepsItsLimit() {
        gate.timeout = Duration.ofSeconds(10)
        gate.attach(requester)
        foreground()
        val first = check()
        requester.next()
        joined(1)
        clock.now.addAndGet(Duration.ofSeconds(6).toNanos())
        gate.handOver(requester)
        gate.attach(FakeRequester())
        clock.now.addAndGet(Duration.ofSeconds(5).toNanos())
        assertFalse(first.answer())
    }

    @Test
    fun aRequestThatCameToStartWhileHandingOverStartsOnTheNextRequester() {
        val posted = LinkedBlockingQueue<Runnable>()
        val queued = LocalNetworkGate(permission, { posted.put(it) }, clock)
        queued.attach(requester)
        queued.follow(AppEvent.Foreground(1))
        queued.beginTurn()
        val first = threads.submit<Boolean> { queued.allow("box", null) }
        val start = checkNotNull(posted.poll(5, TimeUnit.SECONDS))
        queued.handOver(requester)
        // The main thread runs the start between the two activities: it waits for the next one.
        start.run()
        assertTrue(requester.asked.isEmpty())
        assertFalse(first.isDone)
        val next = FakeRequester()
        queued.attach(next)
        val generation = next.next()
        queued.onRequestResult(generation, true)
        assertTrue(first.answer())
    }

    @Test
    fun aRequestHandedOnEndsWithTheBackgroundOrTheTurn() {
        val enders: List<(LocalNetworkGate) -> Unit> =
            listOf(
                { it.follow(AppEvent.Background(2)) },
                { it.endTurn() },
            )
        for (end in enders) {
            val gate = LocalNetworkGate(permission, direct, clock)
            gate.attach(requester)
            gate.follow(AppEvent.Foreground(1))
            gate.beginTurn()
            val before = gate.joins
            val first = threads.submit<Boolean> { gate.allow("box", null) }
            requester.next()
            joined(before + 1, gate)
            gate.handOver(requester)
            end(gate)
            assertFalse(first.answer())
            assertNull(gate.openGeneration)
        }
    }

    @Test
    fun onlyTheAttachedRequesterHandsOn() {
        gate.attach(requester)
        foreground()
        val first = check()
        requester.next()
        joined(1)
        gate.handOver(FakeRequester())
        assertEquals(requester, gate.attachedRequester)
        // A plain attach after it still ends the open request.
        gate.attach(FakeRequester())
        assertFalse(first.answer())
    }

    @Test
    fun theAppLimitEndsTheWait() {
        gate.timeout = Duration.ofSeconds(10)
        gate.attach(requester)
        foreground()
        val first = check()
        requester.next()
        joined(1)
        clock.now.addAndGet(Duration.ofSeconds(11).toNanos())
        assertFalse(first.answer())
    }

    @Test
    fun aCheckOutsideATurnIsNoWithoutAsking() {
        gate.attach(requester)
        foreground()
        gate.endTurn()
        // A late check of the attempt that ended asks nobody.
        assertFalse(check().answer())
        assertTrue(requester.asked.isEmpty())
        assertEquals(0, gate.latestGeneration)
    }

    @Test
    fun aTimedOutRequestTakesNoLateAnswer() {
        gate.timeout = Duration.ofSeconds(10)
        gate.attach(requester)
        foreground()
        val first = check()
        val old = requester.next()
        clock.now.addAndGet(Duration.ofSeconds(11).toNanos())
        assertFalse(first.answer())
        // The next check starts a new request; the late answer of the old one ends nothing.
        val second = check()
        assertEquals(old + 1, requester.next())
        joined(2)
        gate.onRequestResult(old, true)
        assertEquals(old + 1, gate.openGeneration)
        assertFalse(second.isDone)
        gate.endTurn()
        assertFalse(second.answer())
    }

    @Test
    fun checksThatJoinARequestShareItsDeadline() {
        gate.timeout = Duration.ofSeconds(10)
        gate.attach(requester)
        foreground()
        val first = check()
        requester.next()
        clock.now.addAndGet(Duration.ofSeconds(8).toNanos())
        val second = check()
        joined(2)
        clock.now.addAndGet(Duration.ofSeconds(3).toNanos())
        assertFalse(first.answer())
        assertFalse(second.answer())
    }

    @Test
    fun theTimeoutComesFromTheLibrarySetting() {
        gate.useSettings(listOf(SettingEntry(LocalNetworkGate.TIMEOUT_KEY, "30s", "test")))
        assertEquals(Duration.ofSeconds(30), gate.timeout)
        gate.useSettings(listOf(SettingEntry(LocalNetworkGate.TIMEOUT_KEY, "soon", "test")))
        assertEquals(Duration.ofSeconds(30), gate.timeout)
    }

    @Test
    fun anyThrowableIsNo() {
        permission.throwing = OutOfMemoryError("for the test")
        assertFalse(gate.allow("box", null))
        permission.throwing = null
        // A requester that throws ends its request with no.
        gate.attach(requester)
        foreground()
        requester.throwing = true
        assertFalse(check().answer())
        // A main thread that refuses the request ends it with no too.
        val refusing = LocalNetworkGate(permission, { throw IllegalStateException("no main thread") }, clock)
        refusing.attach(requester)
        refusing.follow(AppEvent.Foreground(1))
        refusing.beginTurn()
        assertFalse(refusing.allow("box", null))
    }

    @Test
    fun aGrantedRequestLetsLaterChecksPassWithoutAsking() {
        gate.attach(requester)
        foreground()
        val first = check()
        val generation = requester.next()
        permission.granted = true
        gate.onRequestResult(generation, true)
        assertTrue(first.answer())
        assertTrue(gate.allow("box", null))
        assertEquals(1, gate.latestGeneration)
        assertTrue(requester.asked.isEmpty())
    }

    @Test
    fun theRequestRunsOnTheMainThreadExecutor() {
        val posted = CopyOnWriteArrayList<Runnable>()
        val queued = LocalNetworkGate(permission, { posted += it }, clock)
        queued.attach(requester)
        queued.follow(AppEvent.Foreground(1))
        queued.beginTurn()
        val waiting = threads.submit<Boolean> { queued.allow("box", null) }
        joined(1, queued)
        // Nothing reached the requester until the main thread runs the posted call.
        assertTrue(requester.asked.isEmpty())
        assertEquals(1, posted.size)
        posted.single().run()
        val generation = requester.next()
        queued.onRequestResult(generation, true)
        assertTrue(waiting.answer())
    }

    @Test
    fun aYesThatComesAfterTheDeadlineIsNo() {
        gate.timeout = Duration.ofSeconds(10)
        // The answer is recorded after the deadline, before the waiting thread looks at the clock again.
        gate.attach { generation ->
            clock.now.addAndGet(Duration.ofSeconds(11).toNanos())
            gate.onRequestResult(generation, true)
        }
        foreground()
        assertFalse(check().answer())
    }

    @Test
    fun aRequestWhoseDeadlinePassedBeforeTheMainThreadRanItIsNotStarted() {
        val late =
            LocalNetworkGate(
                permission,
                {
                    clock.now.addAndGet(Duration.ofSeconds(11).toNanos())
                    it.run()
                },
                clock,
            )
        late.timeout = Duration.ofSeconds(10)
        late.attach(requester)
        late.follow(AppEvent.Foreground(1))
        late.beginTurn()
        assertFalse(threads.submit<Boolean> { late.allow("box", null) }.answer())
        assertTrue(requester.asked.isEmpty())
    }

    @Test
    fun anEndThatComesWhileTheRequesterRunsWaitsForItsCall() {
        val posted = LinkedBlockingQueue<Runnable>()
        val queued = LocalNetworkGate(permission, { posted.put(it) }, clock)
        val inRequest = CountDownLatch(1)
        val leave = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        queued.attach {
            inRequest.countDown()
            leave.await(5, TimeUnit.SECONDS)
            events += "request returned"
        }
        queued.follow(AppEvent.Foreground(1))
        queued.beginTurn()
        val waiting = threads.submit<Boolean> { queued.allow("box", null) }
        val main = Thread(checkNotNull(posted.poll(5, TimeUnit.SECONDS))).apply { start() }
        assertTrue(inRequest.await(5, TimeUnit.SECONDS))
        val ending =
            Thread {
                queued.endTurn()
                events += "endTurn returned"
            }.apply { start() }
        // The end waits to take the gate's lock, while the requester still runs.
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!queued.waitsForLock(ending)) check(System.nanoTime() < end) { "the end did not reach the lock" }
        leave.countDown()
        main.join(5000)
        ending.join(5000)
        assertEquals(listOf("request returned", "endTurn returned"), events)
        assertFalse(waiting.answer())
    }

    @Test
    fun aRequesterThatThrowsAfterAYesEndsItsRequestWithNo() {
        gate.attach { generation ->
            gate.onRequestResult(generation, true)
            throw IllegalStateException("for the test")
        }
        foreground()
        assertFalse(check().answer())
    }
}
