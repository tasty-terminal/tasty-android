package dev.tasty.android.net

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /** Waits until [future] waits for an answer, that is, is not done for a while. */
    private fun Future<Boolean>.stillWaits(): Boolean {
        Thread.sleep(100)
        return !isDone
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
        assertTrue(first.stillWaits())
        // An answer of another generation ends nothing.
        gate.onRequestResult(generation + 1, true)
        assertTrue(first.stillWaits())
        gate.onRequestResult(generation, true)
        assertTrue(first.answer())
    }

    @Test
    fun checksThatComeTogetherShareOneRequest() {
        gate.attach(requester)
        foreground()
        val one = check()
        val generation = requester.next()
        assertTrue(one.stillWaits())
        val two = check()
        assertTrue(two.stillWaits())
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
        gate.beginTurn()
        val second = check()
        val new = requester.next()
        assertEquals(old + 1, new)
        // The answer of the first request comes late: the second request still waits.
        gate.onRequestResult(old, true)
        assertTrue(second.stillWaits())
        gate.onRequestResult(new, true)
        assertTrue(second.answer())
    }

    @Test
    fun waitersEndWhenTheTurnEnds() {
        gate.attach(requester)
        foreground()
        val waits = listOf(check(), check())
        requester.next()
        assertTrue(waits.all { it.stillWaits() })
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
        val third = check()
        requester.next()
        gate.detach(FakeRequester())
        assertTrue(third.stillWaits())
        gate.endTurn()
        assertFalse(third.answer())
    }

    @Test
    fun theAppLimitEndsTheWait() {
        gate.timeout = Duration.ofSeconds(10)
        gate.attach(requester)
        foreground()
        val first = check()
        requester.next()
        assertTrue(first.stillWaits())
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
        gate.onRequestResult(old, true)
        assertTrue(second.stillWaits())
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
        assertTrue(second.stillWaits())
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
        assertTrue(waiting.stillWaits())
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
        // The end reached the gate's lock and waits there, while the requester still runs.
        assertTrue(ending.parks())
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
