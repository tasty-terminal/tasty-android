package dev.tasty.android.hub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the answers show, what that makes stale, and what is checked before and after a write is held back. */
class HubSeenTest {
    private val base = snapshot()

    @Test
    fun aReadShowsWhatItGotAndAFailureShowsNothingUnlessItMakesNoSense() {
        assertEquals(listOf(Observed.Account(account())), Asked.Got(account()).observed())
        assertEquals(listOf(Observed.Slot(slotSeen())), Asked.Got(slotSeen()).observed())
        for (why in Unread.entries) {
            val expected = listOf(if (why == Unread.Unreadable) Observed.Unsure else Observed.Nothing)
            val list: Asked<AccountSeen> = Asked.Failed(why)
            val slot: Asked<SlotSeen> = Asked.Failed(why)
            assertEquals("$why", expected, list.observed())
            assertEquals("$why", expected, slot.observed())
        }
    }

    @Test
    fun onlyASuccessTheHubConfirmedIsSure() {
        assertEquals(listOf(Observed.Saved(1, 5)), SaveAnswer.Saved(1, 5, null).observed())
        assertEquals(listOf(Observed.Cleared(1, 5)), ClearAnswer.Cleared(1, 5, null).observed())
        assertEquals(
            listOf(Observed.Committed(11, 2, listOf(5, 6, 1))),
            KeyAnswer.Committed(11, 2, listOf(5, 6, 1), null).observed(),
        )

        val slot = listOf(Observed.Slot(slotSeen()), Observed.Unsure)
        assertEquals(slot, SaveAnswer.Saved(1, 5, slotSeen()).observed())
        assertEquals(slot, SaveAnswer.SlotChanged(slotSeen()).observed())

        val whole = listOf(Observed.Account(account()), Observed.Unsure)
        assertEquals(whole, SaveAnswer.KeyStateChanged(account()).observed())
        assertEquals(whole, ClearAnswer.Cleared(1, 5, account()).observed())
        assertEquals(whole, KeyAnswer.Committed(11, 2, listOf(5, 6, 1), account()).observed())
        for (maybeApplied in listOf(true, false)) {
            assertEquals(whole, ClearAnswer.Changed(account(), maybeApplied).observed())
            assertEquals(whole, KeyAnswer.Superseded(account(), maybeApplied).observed())
        }

        for (unconfirmed in listOf(null) + Unconfirmed.entries) {
            val failure = WriteFailure(unconfirmed, Unread.Offline)
            assertEquals("$failure", listOf(Observed.Unsure), SaveAnswer.Failed(failure).observed())
            assertEquals("$failure", listOf(Observed.Unsure), ClearAnswer.Failed(failure).observed())
            assertEquals("$failure", listOf(Observed.Unsure), KeyAnswer.Failed(failure).observed())
        }
    }

    @Test
    fun whatWasSeenGoesToOnePlace() {
        assertEquals(Into.Judged, Observed.Account(account()).goesTo())
        assertEquals(Into.Floor, Observed.Slot(slotSeen()).goesTo())
        assertEquals(Into.Record, Observed.Saved(1, 5).goesTo())
        assertEquals(Into.Record, Observed.Cleared(1, 5).goesTo())
        assertEquals(Into.Record, Observed.Committed(11, 2, listOf(5, 6, 1)).goesTo())
        assertEquals(null, Observed.Unsure.goesTo())
        assertEquals(null, Observed.Nothing.goesTo())
    }

    @Test
    fun theFloorOnlyRises() {
        val first = Floor.None.with(slotSeen(number = 2, generation = 7, keyEpoch = 3))
        assertEquals(Floor(3, listOf(null, 7, null)), first)
        // Each number by itself: the older epoch does not hold back the newer generation.
        assertEquals(Floor(3, listOf(null, 8, null)), first.with(slotSeen(2, generation = 8, keyEpoch = 2)))
        assertEquals(Floor(4, listOf(null, 7, null)), first.with(slotSeen(2, generation = 6, keyEpoch = 4)))
        assertEquals(Floor(3, listOf(1, 7, null)), first.with(slotSeen(1, generation = 1, keyEpoch = 1)))
    }

    @Test
    fun anotherKeyStateMakesEverythingStale() {
        // The same epoch with another key state is what a Hub restored from a backup gives.
        val others =
            listOf(
                Observed.Account(account(keyState = OTHER_KEY_STATE)),
                Observed.Account(account(keyState = null)),
                Observed.Account(account(keyEpoch = 2)),
                Observed.Slot(slotSeen(keyEpoch = 2)),
                Observed.Committed(11, 2, listOf(4, 5, 0)),
                Observed.Unsure,
            )
        for (seen in others) assertEquals("$seen", StaleMark.All, base.staleBy(seen))
    }

    @Test
    fun anotherGenerationMakesItsSlotStale() {
        val slot1 = setOf(StaleMark.Slot1)
        assertEquals(slot1, base.staleBy(Observed.Account(account(generations = listOf(5, 5, 0)))))
        // An older one is another one too.
        assertEquals(slot1, base.staleBy(Observed.Slot(slotSeen(generation = 3))))
        assertEquals(slot1, base.staleBy(Observed.Saved(1, 5)))
        assertEquals(setOf(StaleMark.Slot2), base.staleBy(Observed.Cleared(2, 6)))
        assertEquals(
            setOf(StaleMark.Slot1, StaleMark.Slot3),
            base.staleBy(Observed.Account(account(generations = listOf(5, 5, 1)))),
        )
        assertEquals(setOf(StaleMark.Slot3), base.staleBy(Observed.Committed(11, 1, listOf(4, 5, 1))))
    }

    @Test
    fun theSameStateMakesNothingStale() {
        val none = emptySet<StaleMark>()
        assertEquals(none, base.staleBy(Observed.Account(account())))
        // The revision alone says nothing about the parts a write relies on.
        assertEquals(none, base.staleBy(Observed.Account(account(revision = 11))))
        assertEquals(none, base.staleBy(Observed.Slot(slotSeen())))
        assertEquals(none, base.staleBy(Observed.Committed(11, 1, listOf(4, 5, 0))))
        assertEquals(none, base.staleBy(Observed.Nothing))
        // The list is the same and one slot could not be reached.
        for (why in listOf(Unread.Offline, Unread.Busy)) {
            val slot: Asked<SlotSeen> = Asked.Failed(why)
            val seen = Asked.Got(account()).observed() + slot.observed()
            assertEquals("$why", none, seen.flatMap { base.staleBy(it) }.toSet())
        }
    }

    @Test
    fun aMarkStaysAndANewSnapshotHasNone() {
        assertFalse(base.anyStale(StaleMark.All))
        base.mark(setOf(StaleMark.Slot2))
        base.mark(base.staleBy(Observed.Account(account())))
        base.mark(setOf(StaleMark.Slot3))
        assertEquals(setOf(StaleMark.Slot2, StaleMark.Slot3), StaleMark.All.filter(base::isStale).toSet())
        assertFalse(snapshot().anyStale(StaleMark.All))
    }

    @Test
    fun aWriteRestsOnTheKeyStateAndItsSlots() {
        assertEquals(setOf(StaleMark.KeyState, StaleMark.Slot2), Sending.Slot(2).watched())
        assertEquals(StaleMark.entries.toSet(), Sending.Account.watched())
        for (mark in StaleMark.entries) {
            val marked = snapshot().apply { mark(setOf(mark)) }
            val slot = if (mark == StaleMark.KeyState || mark == StaleMark.Slot2) Gate.Halted else Gate.Send
            assertEquals("$mark", slot, beforeSend(closed = false, cancelled = false, marked, Sending.Slot(2)))
            assertEquals("$mark", Gate.Halted, beforeSend(closed = false, cancelled = false, marked, Sending.Account))
        }
    }

    @Test
    fun givingUpComesBeforeTheMarks() {
        val stale = snapshot().apply { mark(StaleMark.All) }
        for (on in listOf(base, stale)) {
            assertEquals(Gate.Dropped, beforeSend(closed = true, cancelled = false, on, Sending.Account))
            assertEquals(Gate.Dropped, beforeSend(closed = false, cancelled = true, on, Sending.Account))
        }
        assertEquals(Gate.Send, beforeSend(closed = false, cancelled = false, base, Sending.Account))
    }

    private fun halted(
        sending: Sending,
        fresh: AccountSeen,
        older: Set<Int> = emptySet(),
    ): Halt = halted(sending, base, Reading.Accepted(snapshot(fresh, older)))

    @Test
    fun aHaltedWriteOfOneSlotLooksAtItsSlot() {
        val slot = Sending.Slot(1)
        for (why in Unread.entries) assertEquals(Halt.NotRead(why), halted(slot, base, Reading.NotRead(why)))
        for (why in Refusal.entries) assertEquals(Halt.Refused, halted(slot, base, Reading.Refused(why)))
        assertEquals(Halt.KeyStateDiffers, halted(slot, account(keyEpoch = 2)))
        assertEquals(Halt.KeyStateDiffers, halted(slot, account(keyState = OTHER_KEY_STATE)))
        assertEquals(Halt.SlotDiffers, halted(slot, account(generations = listOf(5, 5, 0))))
        assertEquals(Halt.Same, halted(slot, account()))
        // Another slot does not matter, whatever became of it.
        assertEquals(Halt.Same, halted(slot, account(generations = listOf(4, 6, 1))))
        assertEquals(Halt.Same, halted(slot, account(generations = listOf(4, 3, 0)), older = setOf(2)))

        // Several at once: the first of the order counts.
        val emptied = listOf(true, false, true)
        assertEquals(Halt.SlotEmptied, halted(slot, account(generations = listOf(5, 5, 0), empty = emptied)))
        assertEquals(
            Halt.KeyStateDiffers,
            halted(slot, account(keyEpoch = 2, generations = listOf(5, 5, 0), empty = emptied)),
        )
        assertEquals(
            Halt.Refused,
            halted(slot, account(keyEpoch = 2, generations = listOf(3, 5, 0)), older = setOf(1)),
        )
        // A slot that was empty before was not emptied.
        assertEquals(Halt.SlotDiffers, halted(Sending.Slot(3), account(generations = listOf(4, 5, 2))))
    }

    @Test
    fun aHaltedWriteOfTheAccountLooksAtEverySlot() {
        val whole = Sending.Account
        for (why in Unread.entries) assertEquals(Halt.NotRead(why), halted(whole, base, Reading.NotRead(why)))
        for (why in Refusal.entries) assertEquals(Halt.Refused, halted(whole, base, Reading.Refused(why)))
        assertEquals(Halt.KeyStateDiffers, halted(whole, account(keyEpoch = 2, generations = listOf(5, 5, 0))))
        assertEquals(Halt.OtherSlotDiffers, halted(whole, account(generations = listOf(4, 6, 0))))
        assertEquals(
            Halt.OtherSlotDiffers,
            halted(whole, account(generations = listOf(5, 5, 0), empty = listOf(true, false, true))),
        )
        assertEquals(Halt.Refused, halted(whole, account(generations = listOf(4, 3, 0)), older = setOf(2)))
        assertEquals(Halt.Same, halted(whole, account()))
    }

    @Test
    fun aPassphraseChangeThatCouldNotReadGoesOnByTheReason() {
        assertEquals(
            mapOf(
                Unread.Expired to PasswordUnread.ExpiredOnPage,
                Unread.Store to PasswordUnread.SecretsScreen,
                Unread.Offline to PasswordUnread.WordsNow,
                Unread.Busy to PasswordUnread.WordsNow,
                Unread.Unreadable to PasswordUnread.WordsNow,
            ),
            Unread.entries.associateWith(::passwordUnread),
        )
    }

    @Test
    fun theTextsLeaveOutTheAccountAndTheKeyState() {
        for (text in listOf("$base", "${account()}", "${Reading.Accepted(base)}", "${Observed.Account(account())}")) {
            assertFalse(text, "mode" in text || "\"account\"" in text || "accountId" in text)
        }
        assertEquals("KeyStateSeen", "$KEY_STATE")
        assertNotEquals(KEY_STATE, OTHER_KEY_STATE)
    }

    @Test
    fun thereAreThreeSlots() {
        assertTrue((1..SLOT_COUNT).map(StaleMark::forSlot).toSet() == StaleMark.All - StaleMark.KeyState)
        for (number in listOf(0, 4)) {
            assertThrows(IllegalArgumentException::class.java) { StaleMark.forSlot(number) }
            assertThrows(IllegalArgumentException::class.java) { slotSeen(number = number) }
        }
    }
}
