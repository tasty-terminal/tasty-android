package dev.tasty.android.hub

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The line of a sign-in: which request goes out when, with every step held until the test runs it. */
class HubSeatTest {
    private val line = Steps()
    private val io = Steps()
    private val main = Steps()
    private val scope = CoroutineScope(SupervisorJob() + line)
    private val port = FakePort()
    private val seat = HubSeat("account", 1, port, scope, io, main)

    @After
    fun endTheLine() {
        scope.cancel()
        settle()
    }

    /** Runs everything that waits, and what follows from it. */
    private fun settle() {
        while (line.waiting + io.waiting + main.waiting > 0) {
            line.run()
            io.run()
            main.run()
        }
    }

    private fun <T> Deferred<Ended<T>>.end(): Ended<T> {
        assertTrue("the job has not ended", isCompleted)
        return runBlocking { await() }
    }

    private fun read(on: HubSeat = seat): Deferred<Ended<Asked<AccountSeen>>> =
        on.submit(Errand()) { ask { overview() }.also { saw(it.observed()) } }

    private fun clear(
        base: Snapshot,
        errand: Errand = Errand(),
        on: HubSeat = seat,
    ): Deferred<Ended<Sent<ClearAnswer>>> =
        on.submit(errand) { send(base, Sending.Slot(1)) { clearSlot(1, base.slot(1).generation) } }

    private fun held(snapshot: Snapshot = snapshot()): Snapshot {
        val held = seat.submit(Errand()) { hold(snapshot) }
        settle()
        assertEquals(Ended.Done(snapshot), held.end())
        return snapshot
    }

    @Test
    fun theSecondReadWaitsForTheFirstRequest() {
        port.overviews += Asked.Got(account())
        port.overviews += Asked.Got(account(revision = 11))
        val first = read()
        val second = read()
        line.run()
        // The request of the first is held; only it is there.
        assertEquals(1, io.waiting)
        io.runOne()
        assertEquals(listOf("overview"), port.calls)
        assertEquals(0, io.waiting)

        settle()
        assertEquals(listOf("overview", "overview"), port.calls)
        assertEquals(Ended.Done(Asked.Got(account())), first.end())
        assertEquals(Ended.Done(Asked.Got(account(revision = 11))), second.end())
    }

    @Test
    fun theNextRequestWaitsForTheFilesOfTheJobBefore() {
        port.overviews += Asked.Got(account())
        port.overviews += Asked.Got(account())
        var written = false
        seat.submit(Errand()) {
            ask { overview() }
            files { written = true }
        }
        val second = read()
        line.run()
        io.runOne()
        line.run()
        // The first request is over and its record is not written yet.
        assertFalse(written)
        assertEquals(1, io.waiting)
        assertEquals(1, port.calls.size)

        io.runOne()
        assertTrue(written)
        assertEquals(1, port.calls.size)
        settle()
        assertEquals(2, port.calls.size)
        assertEquals(Ended.Done(Asked.Got(account())), second.end())
    }

    @Test
    fun theNextRequestWaitsForTheMainThread() {
        port.overviews += Asked.Got(account())
        port.overviews += Asked.Got(account())
        var shown = false
        seat.submit(Errand()) {
            ask { overview() }
            show { shown = true }
        }
        read()
        line.run()
        io.run()
        line.run()
        assertEquals(1, main.waiting)
        assertEquals(0, io.waiting)
        assertEquals(1, port.calls.size)

        main.runOne()
        assertTrue(shown)
        settle()
        assertEquals(2, port.calls.size)
    }

    @Test
    fun aJobThatFailsDoesNotEndTheLine() {
        port.overviews += Asked.Got(account())
        val failed = seat.submit(Errand()) { files { throw IOException("full") } }
        // A cancellation that is not the line's own is a failure of the job too.
        val late = seat.submit(Errand()) { withTimeout(0) { ask { overview() } } }
        val next = read()
        settle()
        assertEquals("full", (failed.end() as Ended.Failed).cause.message)
        assertTrue((late.end() as Ended.Failed).cause is TimeoutCancellationException)
        assertEquals(Ended.Done(Asked.Got(account())), next.end())
        assertEquals(1, port.calls.size)
    }

    @Test
    fun closingEndsTheWaitingJobsAndLeavesTheNextSeatAlone() {
        val steps = ArrayList<String>()
        port.overviews += Asked.Got(account())
        val running =
            seat.submit(Errand()) {
                val answer = ask { overview() }
                steps += "answer"
                saw(answer.observed())
                files { steps += "files" }
                show { steps += "show" }
            }
        val waiting = clear(snapshot())
        line.run()
        assertEquals(1, io.waiting)
        seat.close()
        assertEquals(Ended.Dropped, waiting.end())
        assertFalse(running.isCompleted)

        // The new sign-in has the same generations and does not wait for the old request.
        val newPort = FakePort().apply { clears += ClearAnswer.Cleared(1, 5, null) }
        val newIo = Steps()
        val newSeat = HubSeat("another", 2, newPort, scope, newIo, main)
        val write = clear(snapshot(), on = newSeat)
        line.run()
        newIo.run()
        line.run()
        val done = Ended.Done(Sent.Answer(ClearAnswer.Cleared(1, 5, null)))
        assertEquals(done, write.end())
        assertFalse(running.isCompleted)

        settle()
        assertEquals(Ended.Dropped, running.end())
        assertEquals(emptyList<String>(), steps)
        assertEquals(emptyList<String>(), port.calls)
        assertEquals(done, write.end())
        assertEquals(listOf("clearSlot 1 @4"), newPort.calls)
    }

    @Test
    fun anAnswerThatComesAfterTheCloseIsThrownAway() {
        val held = held()
        port.reads += Asked.Got(slotGot(slotSeen(generation = 9)))
        port.clears += ClearAnswer.Cleared(1, 5, null)
        port.during = seat::close
        var went = false
        val read =
            seat.submit(Errand()) {
                val answer = ask { readSlot(1) }
                went = true
                saw(answer.observed())
            }
        settle()
        assertEquals(Ended.Dropped, read.end())
        assertEquals(listOf("readSlot 1"), port.calls)
        assertFalse(went)
        assertEquals(Floor.None, seat.floor())
        assertFalse(held.anyStale(StaleMark.All))
    }

    @Test
    fun aStepThatWasOnItsWayWhenTheSeatClosedDoesNothing() {
        for (step in listOf("files", "show")) {
            val seat = HubSeat("account", 1, port, scope, io, main)
            var ran = false
            val job =
                seat.submit(Errand()) {
                    if (step == "files") files { ran = true } else show { ran = true }
                }
            line.run()
            assertEquals(step, 1, io.waiting + main.waiting)
            seat.close()
            settle()
            assertFalse(step, ran)
            assertEquals(step, Ended.Dropped, job.end())
        }
    }

    @Test
    fun aClosedSeatTakesNoJobs() {
        seat.close()
        assertEquals(Ended.Dropped, read().end())
        settle()
        assertEquals(emptyList<String>(), port.calls)
    }

    @Test
    fun everyJobEndsWhenTheScopeEnds() {
        val running = read()
        val waiting = read()
        line.run()
        scope.cancel()
        settle()
        assertEquals(Ended.Dropped, running.end())
        assertEquals(Ended.Dropped, waiting.end())
        assertEquals(Ended.Dropped, read().end())
        assertEquals(emptyList<String>(), port.calls)
    }

    @Test
    fun aWaitingJobThatIsCancelledSendsNothing() {
        port.overviews += Asked.Got(account())
        val errand = Errand()
        read()
        val write = clear(snapshot(), errand)
        line.run()
        assertTrue(errand.cancel())
        settle()
        assertEquals(Ended.Dropped, write.end())
        assertEquals(listOf("overview"), port.calls)
    }

    @Test
    fun aReadThatIsCancelledStillCounts() {
        val held = held()
        port.reads += Asked.Got(slotGot(slotSeen(generation = 9)))
        val errand = Errand()
        port.during = { assertTrue(errand.cancel()) }
        var written = false
        var shown: Boolean? = null
        seat.submit(errand) {
            saw(ask { readSlot(1) }.observed())
            files { written = true }
            show { shown = !cancelled }
        }
        settle()
        assertTrue(held.isStale(StaleMark.Slot1))
        assertEquals(9L, seat.floor().generations[0])
        assertTrue(written)
        assertEquals(false, shown)
    }

    @Test
    fun cancellingRightBeforeTheRequestWins() {
        val errand = Errand()
        val write = clear(snapshot(), errand)
        line.run()
        // The job has begun, and its request is next.
        assertEquals(1, io.waiting)
        assertTrue(errand.cancel())
        settle()
        assertEquals(Ended.Dropped, write.end())
        assertEquals(emptyList<String>(), port.calls)
    }

    @Test
    fun aWriteThatWasSentCannotBeCancelled() {
        port.clears += ClearAnswer.Cleared(1, 5, null)
        val errand = Errand()
        var cancelled: Boolean? = null
        port.during = { cancelled = errand.cancel() }
        val write = clear(snapshot(), errand)
        settle()
        assertEquals(false, cancelled)
        assertFalse(errand.cancelled)
        assertEquals(Ended.Done(Sent.Answer(ClearAnswer.Cleared(1, 5, null))), write.end())
        assertEquals(listOf("clearSlot 1 @4"), port.calls)
    }

    @Test
    fun oneErrandCanSendSeveralWrites() {
        port.clears += ClearAnswer.Cleared(1, 5, null)
        port.keys += KeyAnswer.Committed(12, 2, listOf(6, 6, 1), null)
        val base = snapshot()
        val both =
            seat.submit(Errand()) {
                send(base, Sending.Slot(1)) { clearSlot(1, 4) }
                send(base, Sending.Account) { replaceKeyState(FakeKeyRequest("on")) }
            }
        settle()
        assertTrue(both.end() is Ended.Done)
        assertEquals(listOf("clearSlot 1 @4", "replaceKeyState on"), port.calls)
    }

    @Test
    fun aWriteFromAStaleSnapshotIsNeverSent() {
        val form = held()
        port.overviews += Asked.Got(account(keyEpoch = 2, keyState = OTHER_KEY_STATE))
        read()
        settle()
        port.calls.clear()

        val errand = Errand()
        val save =
            seat.submit(errand) { send(form, Sending.Slot(1)) { saveSlot(FakeSave("form")) } }
        settle()
        assertEquals(Ended.Done(Sent.Halted), save.end())
        assertEquals(emptyList<String>(), port.calls)
        // It was not sent, so it can still be cancelled.
        assertTrue(errand.cancel())

        // A read that looks like the form again changes nothing about it.
        port.overviews += Asked.Got(account())
        read()
        val again = clear(form)
        settle()
        assertEquals(Ended.Done(Sent.Halted), again.end())
        assertEquals(listOf("overview"), port.calls)

        // What the user makes from the new reading is sent.
        port.saves += SaveAnswer.Saved(1, 5, null)
        val fresh = held()
        seat.submit(Errand()) { send(fresh, Sending.Slot(1)) { saveSlot(FakeSave("fresh")) } }
        settle()
        assertEquals(listOf("overview", "saveSlot fresh"), port.calls)
    }

    @Test
    fun whatTheJobBeforeSawStopsAWriteThatWasWaiting() {
        val form = held()
        port.reads += Asked.Got(slotGot(slotSeen(generation = 6)))
        seat.submit(Errand()) { saw(ask { readSlot(1) }.observed()) }
        val write = clear(form)
        settle()
        assertEquals(Ended.Done(Sent.Halted), write.end())
        assertEquals(listOf("readSlot 1"), port.calls)
    }

    @Test
    fun whatWasSeenMarksEverySnapshotThatIsHeld() {
        val one = held()
        val two = held()
        val loose = snapshot()
        seat.submit(Errand()) { saw(listOf(Observed.Slot(slotSeen(number = 2, generation = 6)))) }
        settle()
        for (snapshot in listOf(one, two)) {
            assertTrue(snapshot.isStale(StaleMark.Slot2))
            assertFalse(snapshot.anyStale(StaleMark.All - StaleMark.Slot2))
        }
        assertFalse(loose.anyStale(StaleMark.All))
        assertEquals(Floor(1, listOf(null, 6, null)), seat.floor())

        // Only a single slot raises the floor.
        seat.submit(Errand()) {
            saw(listOf(Observed.Account(account(keyEpoch = 5)), Observed.Saved(1, 9), Observed.Unsure))
        }
        settle()
        assertEquals(Floor(1, listOf(null, 6, null)), seat.floor())
        assertTrue(one.isStale(StaleMark.KeyState))

        seat.forgetFloor()
        assertEquals(Floor.None, seat.floor())
    }

    @Test
    fun aKeyThatWasBegunBeforeTheDeleteIsNotStored() {
        var stored = 0
        val before = seat.keyNumber()
        assertEquals(1, seat.putKey(before) { ++stored })
        assertSame(SignOut.Done, seat.dropKey { SignOut.Done })
        assertNull(seat.putKey(before) { ++stored })
        assertEquals(1, stored)
        assertEquals(2, seat.putKey(seat.keyNumber()) { ++stored })
    }

    @Test
    fun aSeatWhoseKeyIsOverStoresNoKey() {
        var stored = 0
        // The control: a delete that was not the last one.
        seat.dropKey(last = { false }) {}
        assertEquals(1, seat.putKey(seat.keyNumber()) { ++stored })
        assertFalse(seat.keyDroppedSince(seat.keyNumberNow()))

        assertSame(SignOut.Done, seat.dropKey(last = { it == SignOut.Done }) { SignOut.Done })
        repeat(2) {
            assertNull(seat.putKey(seat.keyNumber()) { ++stored })
            assertNull(seat.putKey(seat.keyNumberNow()) { ++stored })
            assertTrue(seat.keyDroppedSince(seat.keyNumberNow()))
            // Another delete does not take it back.
            seat.dropKey {}
        }
        assertEquals(1, stored)
    }

    @Test
    fun theNumberOfTheKeyIsThereWhileTheKeyIsBeingDeleted() {
        val before = seat.keyNumberNow()
        assertFalse(seat.keyDroppedSince(before))
        val meanwhile =
            seat.dropKey {
                // On another thread, which would wait for the lock.
                CompletableFuture.supplyAsync { seat.keyNumberNow() }.get(10, TimeUnit.SECONDS)
            }
        assertEquals(seat.keyNumber(), meanwhile)
        assertTrue(seat.keyDroppedSince(before))
    }
}
