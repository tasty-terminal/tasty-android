package dev.tasty.android.hub

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_account.KeyStateRequest
import uniffi.tasty_account.NewMode
import uniffi.tasty_account.SlotSave
import uniffi.tasty_account.startOver

/**
 * What each end of a write becomes for the app: a success of the Hub, one that was only seen
 * afterwards, a lost answer, a refusal, and a failure that changed nothing.
 */
@RunWith(AndroidJUnit4::class)
class HubFfiWritesTest {
    private val app: Context = InstrumentationRegistry.getInstrumentation().targetContext

    /** Another device saves in slot 1 before the request is handled. */
    private val otherSave = Fault(before = { write(1, OTHER) })
    private val otherKeyState = Fault(before = { changeKeyState() })
    private val forgotten = Fault(before = { forgetRequestIds() })
    private val broken = Fault.answer(HubReply.broken())
    private val busy = Fault.answer(HubReply.busy())

    /** Runs [block] with a Hub and a signed-in device of its own. */
    private fun case(block: FakeDevice.() -> Unit) {
        FakeHub().use { hub -> FakeDevice(hub, app).use { it.ready().block() } }
    }

    /** Saves [MINE] in slot 1, which the Hub has at generation 4 and key epoch 1. */
    private fun FakeDevice.save(
        generation: Long = 4,
        keyEpoch: Long = 1,
        account: String = ACCOUNT,
    ): SaveAnswer =
        SlotSave(account, 1u, generation.toULong(), keyEpoch.toULong(), MINE).use { port.saveSlot(FfiSave(1, it)) }

    /** Empties the three slots with a new plain key state, from what the Hub has. */
    private fun FakeDevice.startOver(revision: Long = 10): KeyAnswer =
        startOver(ACCOUNT, 1u, listOf(4u, 5u, 2u), NewMode.Plain).use { change ->
            KeyStateRequest(change, revision.toULong()).use { port.replaceKeyState(FfiKeyRequest(it)) }
        }

    /** The write was sent [count] times, each time the same. */
    private fun FakeDevice.assertSent(
        route: Route,
        count: Int,
        ifMatch: String? = "\"4\"",
    ) {
        val sent = hub.requests(route)
        assertEquals(count, sent.size)
        for (request in sent) {
            assertEquals(ifMatch, request.ifMatch)
            assertTrue("$sent", request.sameAs(sent.first()))
        }
    }

    private fun FakeDevice.generation(slot: Int): Long = hub.change { slots[slot - 1].generation }

    private fun failure(
        unconfirmed: Unconfirmed?,
        why: Unread,
    ) = WriteFailure(unconfirmed, why)

    private fun account(
        revision: Long,
        slot1: SlotMark,
    ) = AccountSeen(
        ACCOUNT,
        revision,
        1,
        KeyStateSeen(PLAIN_KEY_STATE),
        listOf(slot1, SlotMark(5, false, 2), SlotMark(2, true, 0)),
    )

    @Test
    fun aSaveThatTheHubConfirms() {
        case {
            assertEquals(SaveAnswer.Saved(1, 5, null), save())
            assertSent(Route.SaveSlot, 1)
            assertTrue(hub.change { slots[0].payload.contentEquals(MINE) })
        }
        // The answer is lost, and the Hub gives it again for the same request.
        case {
            hub.next(Route.SaveSlot, Fault.cutAfter())
            assertEquals(SaveAnswer.Saved(1, 5, null), save())
            assertSent(Route.SaveSlot, 2)
            assertEquals(5L, generation(1))
        }
        case {
            hub.next(Route.SaveSlot, Fault.cutBefore())
            assertEquals(SaveAnswer.Saved(1, 5, null), save())
            assertSent(Route.SaveSlot, 2)
            assertEquals(5L, generation(1))
        }
    }

    @Test
    fun aSaveThatIsFoundInTheSlot() =
        case {
            hub.next(Route.SaveSlot, Fault.cutAfter(), forgotten)
            assertEquals(SaveAnswer.Saved(1, 5, SlotSeen(1, 5, 1, empty = false)), save())
            assertSent(Route.SaveSlot, 2)
            assertEquals(1, hub.requests(Route.ReadSlot).size)
        }

    @Test
    fun aSaveAfterAnotherDevice() {
        case {
            hub.next(Route.SaveSlot, Fault.cutBefore(), otherSave)
            assertEquals(SaveAnswer.SlotChanged(SlotSeen(1, 5, 1, empty = false)), save())
            assertSent(Route.SaveSlot, 2)
        }
        case {
            hub.next(Route.SaveSlot, otherSave)
            assertEquals(SaveAnswer.SlotChanged(SlotSeen(1, 5, 1, empty = false)), save())
            assertSent(Route.SaveSlot, 1)
        }
        case {
            val answer = save(keyEpoch = 2)
            assertEquals(SaveAnswer.KeyStateChanged(account(10, SlotMark(4, false, 1))), answer)
            assertSent(Route.SaveSlot, 1)
        }
    }

    @Test
    fun aRefusedSaveThatCannotBeLookedUp() {
        case {
            hub.next(Route.SaveSlot, otherSave)
            hub.next(Route.ReadSlot, broken)
            assertEquals(SaveAnswer.Failed(failure(Unconfirmed.SlotConflict, Unread.Unreadable)), save())
            assertSent(Route.SaveSlot, 1)
        }
        case {
            hub.next(Route.Overview, busy)
            val expected = SaveAnswer.Failed(failure(Unconfirmed.AccountConflict, Unread.Busy))
            assertEquals(expected, save(keyEpoch = 2))
            assertSent(Route.SaveSlot, 1)
        }
        // The token that the look-up needed could not be stored.
        case {
            hub.next(Route.SaveSlot, Fault(after = { expireAccess() }))
            secrets.writesFail = true
            val expected = SaveAnswer.Failed(failure(Unconfirmed.AccountConflict, Unread.Store))
            assertEquals(expected, save(keyEpoch = 2))
            assertSent(Route.SaveSlot, 1)
            assertEquals(LoginStore.Locked, store.lastFailure)
        }
    }

    @Test
    fun aSaveWhoseAnswerStaysLost() {
        case {
            hub.next(Route.SaveSlot, Fault.cutAfter(), Fault.cutAfter())
            assertEquals(SaveAnswer.Failed(failure(Unconfirmed.Lost, Unread.Offline)), save())
            assertSent(Route.SaveSlot, 2)
            assertEquals(5L, generation(1))
        }
        // A Hub that failed may have saved. The client does not repeat this one.
        case {
            hub.next(Route.SaveSlot, broken)
            assertEquals(SaveAnswer.Failed(failure(Unconfirmed.Lost, Unread.Unreadable)), save())
            assertSent(Route.SaveSlot, 1)
        }
        // The refusal after a lost answer does not make it a mere conflict.
        case {
            hub.next(
                Route.SaveSlot,
                Fault.cutBefore(),
                Fault(before = { write(1, OTHER) }, after = { revokeAll() }),
            )
            assertEquals(SaveAnswer.Failed(failure(Unconfirmed.Lost, Unread.Expired)), save())
            assertSent(Route.SaveSlot, 2)
        }
    }

    @Test
    fun aSaveThatChangedNothing() {
        val answers =
            listOf(
                HubReply.busy() to Unread.Busy,
                HubReply.problem(400, "invalid_request") to Unread.Unreadable,
            )
        for ((reply, why) in answers) {
            case {
                hub.next(Route.SaveSlot, Fault.answer(reply))
                assertEquals(SaveAnswer.Failed(failure(null, why)), save())
                assertSent(Route.SaveSlot, 1)
            }
        }
        case {
            hub.close()
            assertEquals(SaveAnswer.Failed(failure(null, Unread.Offline)), save())
        }
        case {
            hub.change { revokeAll() }
            assertEquals(Asked.Failed(Unread.Expired), port.overview())
            hub.forgetRequests()
            assertEquals(SaveAnswer.Failed(failure(null, Unread.Expired)), save())
            assertEquals(emptyList<Route>(), hub.routes())
        }
        case {
            val other = "99999999-2222-4333-8444-555555555555"
            assertEquals(SaveAnswer.Failed(failure(null, Unread.Unreadable)), save(account = other))
            assertEquals(emptyList<Route>(), hub.routes())
        }
    }

    @Test
    fun aSlotThatIsEmptied() {
        case {
            assertEquals(ClearAnswer.Cleared(1, 5, null), port.clearSlot(1, 4))
            assertSent(Route.ClearSlot, 1)
        }
        case {
            hub.next(Route.ClearSlot, Fault.cutBefore())
            assertEquals(ClearAnswer.Cleared(1, 5, null), port.clearSlot(1, 4))
            assertSent(Route.ClearSlot, 2)
            assertEquals(5L, generation(1))
        }
        // This request has no id, so the second one is refused and the list tells.
        case {
            hub.next(Route.ClearSlot, Fault.cutAfter())
            assertEquals(ClearAnswer.Cleared(1, 5, account(11, SlotMark(5, true, 0))), port.clearSlot(1, 4))
            assertSent(Route.ClearSlot, 2)
            assertEquals(5L, generation(1))
        }
    }

    @Test
    fun aSlotThatIsNotEmptied() {
        case {
            hub.next(Route.ClearSlot, Fault.cutAfter(), otherSave)
            val expected = ClearAnswer.Changed(account(12, SlotMark(6, false, 1)), maybeApplied = true)
            assertEquals(expected, port.clearSlot(1, 4))
            assertSent(Route.ClearSlot, 2)
        }
        case {
            hub.next(Route.ClearSlot, otherSave)
            val expected = ClearAnswer.Changed(account(11, SlotMark(5, false, 1)), maybeApplied = false)
            assertEquals(expected, port.clearSlot(1, 4))
            assertSent(Route.ClearSlot, 1)
        }
        case {
            hub.change { startEmpty() }
            val empty = AccountSeen(ACCOUNT, 0, 0, null, List(SLOT_COUNT) { SlotMark(0, true, 0) })
            assertEquals(ClearAnswer.Changed(empty, maybeApplied = false), port.clearSlot(1, 0))
            assertSent(Route.ClearSlot, 1, ifMatch = "\"0\"")
        }
        case {
            hub.next(Route.ClearSlot, otherSave)
            hub.next(Route.Overview, broken)
            val expected = ClearAnswer.Failed(failure(Unconfirmed.SlotConflict, Unread.Unreadable))
            assertEquals(expected, port.clearSlot(1, 4))
            assertSent(Route.ClearSlot, 1)
        }
    }

    @Test
    fun aKeyStateThatIsReplaced() {
        val committed = KeyAnswer.Committed(11, 2, listOf(5, 6, 3), null)
        case {
            assertEquals(committed, startOver())
            assertSent(Route.ReplaceKeyState, 1, ifMatch = null)
        }
        case {
            hub.next(Route.ReplaceKeyState, Fault.cutAfter())
            assertEquals(committed, startOver())
            assertSent(Route.ReplaceKeyState, 2, ifMatch = null)
            assertEquals(5L, generation(1))
        }
        case {
            hub.next(Route.ReplaceKeyState, Fault.cutAfter(), forgotten)
            val answer = startOver()
            val account = (port.overview() as Asked.Got).value
            assertEquals(committed.copy(observed = account), answer)
            assertEquals(listOf(5L, 6L, 3L), account.slots.map { it.generation })
            assertSent(Route.ReplaceKeyState, 2, ifMatch = null)
        }
    }

    @Test
    fun aKeyStateThatIsNotReplaced() {
        for (lost in listOf(false, true)) {
            case {
                if (lost) hub.next(Route.ReplaceKeyState, Fault.cutBefore())
                hub.next(Route.ReplaceKeyState, otherKeyState)
                val answer = startOver()
                val account = (port.overview() as Asked.Got).value
                assertEquals(KeyAnswer.Superseded(account, maybeApplied = lost), answer)
                assertSent(Route.ReplaceKeyState, if (lost) 2 else 1, ifMatch = null)
            }
        }
        case {
            hub.next(Route.Overview, Fault.cutBefore())
            val expected = KeyAnswer.Failed(failure(Unconfirmed.AccountConflict, Unread.Offline))
            assertEquals(expected, startOver(revision = 9))
            assertSent(Route.ReplaceKeyState, 1, ifMatch = null)
        }
        case {
            hub.next(Route.ReplaceKeyState, Fault.cutAfter(), Fault.cutAfter())
            assertEquals(KeyAnswer.Failed(failure(Unconfirmed.Lost, Unread.Offline)), startOver())
            assertSent(Route.ReplaceKeyState, 2, ifMatch = null)
        }
    }

    private companion object {
        val MINE = byteArrayOf(7, 7, 7)
        val OTHER = byteArrayOf(8)
    }
}
