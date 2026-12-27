package dev.tasty.android.hub

import androidx.annotation.WorkerThread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference

/** Where something that was seen goes. */
internal enum class Into {
    /** It has the mode, so it is judged against the record at once, and raises the record when accepted. */
    Judged,

    /** It has no mode, which the record needs, so it only raises the [Floor] of the seat. */
    Floor,

    /** The Hub confirmed the change, so its generations raise the record. */
    Record,
}

/** Where this goes; null when it shows no state. */
internal fun Observed.goesTo(): Into? =
    when (this) {
        is Observed.Account -> Into.Judged

        is Observed.Slot -> Into.Floor

        is Observed.Saved,
        is Observed.Cleared,
        is Observed.Committed,
        -> Into.Record

        Observed.Unsure,
        Observed.Nothing,
        -> null
    }

/**
 * The newest that single slots have shown in this sign-in, for what the record cannot take. An
 * account that is older than this is refused like one that is older than the record. Only in memory:
 * a read follows whatever raises it, and that puts it in the record.
 */
internal data class Floor(
    val keyEpoch: Long,
    /** Slot 1 first; null for a slot that was not seen. */
    val generations: List<Long?>,
) {
    /** This with what [slot] shows. Nothing ever gets smaller. */
    fun with(slot: SlotSeen): Floor =
        Floor(
            maxOf(keyEpoch, slot.keyEpoch),
            generations.mapIndexed { index, known ->
                if (index == slot.number - 1) maxOf(known ?: slot.generation, slot.generation) else known
            },
        )

    companion object {
        val None = Floor(0, List(SLOT_COUNT) { null })
    }
}

/** The parts of this snapshot that [seen] shows to be out of date. */
internal fun Snapshot.staleBy(seen: Observed): Set<StaleMark> =
    when (seen) {
        is Observed.Account -> {
            if (seen.account.keyEpoch != keyEpoch || seen.account.keyState != keyState) {
                StaleMark.All
            } else {
                staleSlots(seen.account.slots.map { it.generation })
            }
        }

        is Observed.Slot -> {
            if (seen.slot.keyEpoch != keyEpoch) {
                StaleMark.All
            } else {
                staleSlot(seen.slot.number, seen.slot.generation)
            }
        }

        is Observed.Saved -> {
            staleSlot(seen.slot, seen.generation)
        }

        is Observed.Cleared -> {
            staleSlot(seen.slot, seen.generation)
        }

        is Observed.Committed -> {
            if (seen.keyEpoch != keyEpoch) StaleMark.All else staleSlots(seen.generations)
        }

        Observed.Unsure -> {
            StaleMark.All
        }

        Observed.Nothing -> {
            emptySet()
        }
    }

private fun Snapshot.staleSlot(
    number: Int,
    generation: Long,
): Set<StaleMark> = if (slot(number).generation == generation) emptySet() else setOf(StaleMark.forSlot(number))

private fun Snapshot.staleSlots(generations: List<Long>): Set<StaleMark> =
    generations.flatMapIndexed { index, generation -> staleSlot(index + 1, generation) }.toSet()

/** What a write changes. */
internal sealed interface Sending {
    /** One slot under a key state that stays: a save, or emptying a slot. */
    data class Slot(
        val number: Int,
    ) : Sending

    /** The key state with every slot: the first save, a change of the key state, or emptying everything. */
    data object Account : Sending
}

/** The parts of a snapshot that this write relies on. */
internal fun Sending.watched(): Set<StaleMark> =
    when (this) {
        is Sending.Slot -> setOf(StaleMark.KeyState, StaleMark.forSlot(number))
        Sending.Account -> StaleMark.All
    }

/** What becomes of a write right before its request. */
internal enum class Gate {
    /** It is given up, and nobody is told. */
    Dropped,

    /** It was made from a state that is out of date: it is not sent, and the account is read again. */
    Halted,

    Send,
}

/** The check before each request that writes. [base] is the snapshot the write was made from. */
internal fun beforeSend(
    closed: Boolean,
    cancelled: Boolean,
    base: Snapshot,
    sending: Sending,
): Gate =
    when {
        closed || cancelled -> Gate.Dropped
        base.anyStale(sending.watched()) -> Gate.Halted
        else -> Gate.Send
    }

/** What the reading after [Gate.Halted] shows. In every case the write is over and was never sent. */
internal sealed interface Halt {
    data class NotRead(
        val why: Unread,
    ) : Halt

    /** The account is refused, or a slot of the write is an older version. */
    data object Refused : Halt

    data object KeyStateDiffers : Halt

    /** The slot of the write was emptied. */
    data object SlotEmptied : Halt

    data object SlotDiffers : Halt

    /** For a write of the whole account: some slot is not what it was. */
    data object OtherSlotDiffers : Halt

    /**
     * It looks like the base again. The write is still not sent by itself: this may be an old state
     * that came after a newer one. The user can send it again from the new snapshot.
     */
    data object Same : Halt
}

/** Compares [fresh], read after the write of [sending] was halted, with the [base] it was made from. */
internal fun halted(
    sending: Sending,
    base: Snapshot,
    fresh: Reading,
): Halt =
    when (fresh) {
        is Reading.NotRead -> Halt.NotRead(fresh.why)
        is Reading.Refused -> Halt.Refused
        is Reading.Accepted -> halted(sending, base, fresh.snapshot)
    }

private fun halted(
    sending: Sending,
    base: Snapshot,
    now: Snapshot,
): Halt {
    val numbers =
        when (sending) {
            is Sending.Slot -> listOf(sending.number)
            Sending.Account -> (1..SLOT_COUNT).toList()
        }
    val changed = numbers.filter { now.slot(it).differsFrom(base.slot(it)) }
    return when {
        numbers.any { now.slot(it).older } -> Halt.Refused
        now.keyEpoch != base.keyEpoch || now.keyState != base.keyState -> Halt.KeyStateDiffers
        changed.isEmpty() -> Halt.Same
        sending == Sending.Account -> Halt.OtherSlotDiffers
        changed.any { now.slot(it).empty && !base.slot(it).empty } -> Halt.SlotEmptied
        else -> Halt.SlotDiffers
    }
}

private fun SlotState.differsFrom(other: SlotState): Boolean = generation != other.generation || empty != other.empty

/** Where a halted change of the passphrase goes on when the account could not be read. */
internal enum class PasswordUnread {
    /** The screen of the secure storage, with what was typed kept below it. */
    SecretsScreen,

    /** The page stays and says that the sign-in expired. */
    ExpiredOnPage,

    /** The page stays and says at once that nothing was changed. */
    WordsNow,
}

internal fun passwordUnread(why: Unread): PasswordUnread =
    when (why) {
        Unread.Store -> PasswordUnread.SecretsScreen

        Unread.Expired -> PasswordUnread.ExpiredOnPage

        Unread.Offline,
        Unread.Busy,
        Unread.Unreadable,
        -> PasswordUnread.WordsNow
    }

/**
 * One thing the user asked for, which they can cancel until its first write is sent. Whichever of
 * the two comes first wins: a cancelled one is never sent, and one that was sent is not cancelled.
 */
internal class Errand {
    private enum class State { Open, Sent, Cancelled }

    private val state = AtomicReference(State.Open)

    val cancelled: Boolean
        get() = state.get() == State.Cancelled

    /** False when it is too late, because a write was sent. */
    fun cancel(): Boolean = state.compareAndSet(State.Open, State.Cancelled) || cancelled

    /** Called right before each write; false when it was cancelled and must not be sent. */
    internal fun sent(): Boolean = state.compareAndSet(State.Open, State.Sent) || state.get() == State.Sent
}

/** How a job of a [HubSeat] ended. */
internal sealed interface Ended<out T> {
    data class Done<T>(
        val value: T,
    ) : Ended<T>

    /** The seat was closed, or the errand was cancelled in time. Nobody is told. */
    data object Dropped : Ended<Nothing>

    data class Failed(
        val cause: Exception,
    ) : Ended<Nothing>
}

/** What became of a write. */
internal sealed interface Sent<out A> {
    /** It was not sent, because its base is out of date. The job reads the account again ([halted]). */
    data object Halted : Sent<Nothing>

    data class Answer<A>(
        val value: A,
    ) : Sent<A>
}

/**
 * One sign-in and the line of its requests.
 *
 * **The line.** Everything that reads or writes the state of the account is a job in one queue, and
 * one coroutine takes a job only after the one before has ended. A job is more than its request: it
 * also compares what the answer showed ([SeatJob.saw]), changes the files ([SeatJob.files]) and
 * changes the state on the main thread ([SeatJob.show]). So no request goes out from a state that
 * the job before is still changing. A dispatcher with `limitedParallelism(1)` would not do: it lets
 * the next coroutine in whenever a job waits for its files or for the main thread. A job never waits
 * for the user. The answer to a question is a new job.
 *
 * **The end.** A job keeps to the seat it was given to, so its requests cannot go to another
 * account. After [close] nothing more is sent, an answer that still comes is thrown away, and every
 * job ends with [Ended.Dropped]. A new sign-in is a new seat, whose line does not wait for this one.
 *
 * **Stale snapshots.** A write is made from a [Snapshot]. When another state was seen since, even
 * for a moment, the write is not sent ([SeatJob.send]).
 */
internal class HubSeat(
    val accountId: String,
    /** The number of this sign-in in the [HubVault]. */
    val vaultSeat: Long,
    private val port: HubPort,
    scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    // A job that was taken from the queue while the scope ended is given back here.
    private val line = Channel<Entry<*>>(Channel.UNLIMITED, onUndeliveredElement = { it.drop() })

    @Volatile
    var closed = false
        private set

    /** The lock of [floor] and [live]. Nothing else is called under it. */
    private val seenLock = Any()
    private var floor = Floor.None

    /** The snapshots that somebody may still write from. */
    private val live = ArrayList<WeakReference<Snapshot>>()

    /** The lock for changing [keyNumber], and for all that is done with a data key under it. */
    private val keyLock = Any()

    @Volatile
    private var keyNumber = 0L

    /** Whether this seat is done with data keys. Set under [keyLock], and never taken back. */
    @Volatile
    private var keyOver = false

    init {
        scope
            .launch {
                for (entry in line) {
                    // A child of its own, so that a job that is cancelled does not take the line with it.
                    val running = launch { entry.run() }
                    // Also called when the scope ended before the child began.
                    running.invokeOnCompletion { cause -> entry.stopped(cause, lineEnded = !isActive) }
                    running.join()
                }
            }
            // Without its coroutine the line would take jobs that never end.
            .invokeOnCompletion { close() }
    }

    /**
     * Puts [job] at the end of the line. The result never fails; it is [Ended.Dropped] without
     * running [job] when the seat is closed or [errand] is cancelled before its turn. A read that is
     * cancelled later still runs to its end, because what it saw counts ([SeatJob.cancelled]).
     */
    fun <T> submit(
        errand: Errand,
        job: suspend SeatJob.() -> T,
    ): Deferred<Ended<T>> {
        val entry = Entry(errand, job)
        if (line.trySend(entry).isFailure) entry.drop()
        return entry.result
    }

    /**
     * Ends the seat: a sign-out, a sign-in that expired, or another sign-in. The jobs that wait end
     * here, and the running one after its current step. It does not touch the [HubVault], which the
     * caller closes or signs out.
     */
    fun close() {
        closed = true
        line.close()
        while (true) (line.tryReceive().getOrNull() ?: return).drop()
    }

    /** What an account has to reach to be accepted, on top of the record. */
    fun floor(): Floor = synchronized(seenLock) { floor }

    /** For when the user has the record of this device deleted. */
    fun forgetFloor() = synchronized(seenLock) { floor = Floor.None }

    /**
     * The number to begin with when a data key is being made or opened, for [putKey]. It waits for a
     * [dropKey] that is running, so what is read from the device after it is not about to be deleted.
     */
    @WorkerThread
    fun keyNumber(): Long = synchronized(keyLock) { keyNumber }

    /** The same without waiting, for the main thread: when the user hands over a passphrase. */
    fun keyNumberNow(): Long = keyNumber

    /**
     * Whether the data key was deleted since [startedAt], or is being deleted. Always true after the
     * last [dropKey].
     */
    fun keyDroppedSince(startedAt: Long): Boolean = keyOver || startedAt != keyNumber

    /**
     * Deletes the data key with [erase], outside the line. A key that was begun before is not stored
     * after it. When [last] is true for what [erase] returned, the seat is done with data keys: from
     * then on no number stores one, because the key in memory may be the one of a new sign-in.
     *
     * [erase] and the block of [putKey] run under a lock of the seat. They may take [HubVault.lock],
     * so never call the two with that one held, and never call the [HubPort] in them.
     */
    @WorkerThread
    fun <T> dropKey(
        last: (T) -> Boolean = { false },
        erase: () -> T,
    ): T =
        synchronized(keyLock) {
            keyNumber += 1
            erase().also { if (last(it)) keyOver = true }
        }

    /**
     * Stores a data key with [put], in memory or on the device, unless the key was deleted since
     * [startedAt]; then it does nothing and returns null. So it does after the last [dropKey],
     * whatever [startedAt] is.
     */
    @WorkerThread
    fun <T : Any> putKey(
        startedAt: Long,
        put: () -> T,
    ): T? = synchronized(keyLock) { if (!keyOver && startedAt == keyNumber) put() else null }

    /** Ends a job from inside, after the seat was closed or the errand cancelled. */
    private class DroppedException : CancellationException("the job was dropped")

    private inner class Entry<T>(
        private val errand: Errand,
        private val job: suspend SeatJob.() -> T,
    ) {
        val result = CompletableDeferred<Ended<T>>()

        fun drop() {
            result.complete(Ended.Dropped)
        }

        /**
         * Gives a job that was cancelled by [cause] its end; one that ended in [run] keeps its own.
         * With the line still running it is the job's own cancellation, such as a timeout: a failure.
         */
        fun stopped(
            cause: Throwable?,
            lineEnded: Boolean,
        ) {
            val failed = cause is Exception && cause !is DroppedException && !closed && !lineEnded
            result.complete(if (failed) Ended.Failed(cause) else Ended.Dropped)
        }

        suspend fun run() {
            if (closed || errand.cancelled) return drop()
            try {
                val value = SeatJob(errand).job()
                result.complete(if (closed) Ended.Dropped else Ended.Done(value))
            } catch (e: CancellationException) {
                // [stopped] gives the end.
                throw e
            } catch (e: Exception) {
                result.complete(if (closed) Ended.Dropped else Ended.Failed(e))
            }
        }
    }

    /** What a job can do. Each step ends the job when the seat is closed. */
    inner class SeatJob internal constructor(
        private val errand: Errand,
    ) {
        /**
         * Whether the user gave up on it. A read then still does everything but showing its result;
         * [send] looks at it by itself.
         */
        val cancelled: Boolean
            get() = errand.cancelled

        /** Asks the Hub. Only for reads: a write goes through [send]. */
        suspend fun <A> ask(call: HubPort.() -> A): A {
            val answer =
                withContext(io) {
                    dropIfClosed()
                    port.call()
                }
            dropIfClosed()
            return answer
        }

        /**
         * Sends one write that was made from [base]. The check, the point after which it cannot be
         * cancelled, and the request follow each other on one thread.
         */
        suspend fun <A> send(
            base: Snapshot,
            sending: Sending,
            call: HubPort.() -> A,
        ): Sent<A> {
            val sent =
                withContext(io) {
                    when (beforeSend(closed, errand.cancelled, base, sending)) {
                        Gate.Dropped -> {
                            throw DroppedException()
                        }

                        Gate.Halted -> {
                            Sent.Halted
                        }

                        Gate.Send -> {
                            if (!errand.sent()) throw DroppedException()
                            Sent.Answer(port.call())
                        }
                    }
                }
            dropIfClosed()
            return sent
        }

        /**
         * Takes in what an answer showed, before anything else is done with it: raises the floor and
         * marks the snapshots that are out of date now.
         */
        fun saw(seen: List<Observed>) {
            dropIfClosed()
            synchronized(seenLock) {
                live.removeAll { it.get() == null }
                for (one in seen) {
                    if (one is Observed.Slot) floor = floor.with(one.slot)
                    for (reference in live) reference.get()?.let { it.mark(it.staleBy(one)) }
                }
            }
        }

        /** Has [snapshot] marked by every later [saw]. For each accepted reading, before it is shown. */
        fun hold(snapshot: Snapshot): Snapshot {
            synchronized(seenLock) { live += WeakReference(snapshot) }
            return snapshot
        }

        /**
         * Changes the record or the wrapped files, or does other work that blocks. The result is
         * handed over even when the seat was closed meanwhile, because it may be a secret that the
         * job has to clear.
         */
        suspend fun <T> files(block: () -> T): T =
            withContext(io) {
                dropIfClosed()
                block()
            }

        /** Changes the state on the main thread. */
        suspend fun show(block: () -> Unit) =
            withContext(main) {
                dropIfClosed()
                block()
            }

        private fun dropIfClosed() {
            if (closed) throw DroppedException()
        }
    }
}
