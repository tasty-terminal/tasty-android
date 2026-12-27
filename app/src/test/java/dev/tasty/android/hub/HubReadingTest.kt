package dev.tasty.android.hub

import dev.tasty.android.net.KeyVaultException.Kind
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_account.DeviceRecord

/** How an account is read, judged by what this device has seen, and shown. */
class HubReadingTest {
    private val devices = ArrayList<AccountDevice>()

    @After
    fun end() = devices.forEach { it.end() }

    private val plain = plainKeys(1)
    private val encrypted = encryptedKeys(2)

    /** A device that is signed in, with the data key of [keys], and remembers [seen]. */
    private fun device(
        keys: KeyStateSeen? = null,
        seen: DeviceRecord? = null,
    ): AccountDevice {
        val device = AccountDevice(signedInFiles(keys)).also { devices += it }
        device.seen = seen
        return device.open()
    }

    private fun AccountDevice.assertReading(expected: Reading) = assertEquals(expected, last.reading)

    private fun AccountDevice.snapshot() = (last.reading as Reading.Accepted).snapshot

    private fun notRead(why: Unread) = Reading.NotRead(why)

    // Judging

    private fun judge(
        record: DeviceRecord?,
        hub: OnHub,
        floor: Floor = Floor.None,
    ): Verdict {
        val envelope = FakeEnvelope()
        val keys = hub.keys?.let { envelope.keyState(it) as KeyStateRead.Parsed }
        return judged(
            record,
            floor,
            hub.list(),
            keys,
        ) { known, generations -> envelope.judge(known, keys, generations) }
    }

    private fun accepted(verdict: Verdict) = verdict as Verdict.Accepted

    @Test
    fun anAccountIsAcceptedOrRefusedByTheRecord() {
        val hub = OnHub(encrypted)
        assertEquals(seen(encrypted, 4, 5, 0), accepted(judge(null, hub)).kept)
        assertEquals(seen(encrypted, 4, 5, 0), accepted(judge(seen(plain, 4, 1, null), hub)).kept)
        assertEquals(Verdict.Refused(Refusal.Stale), judge(seen(encryptedKeys(3), 1, 1, 0), hub))
        assertEquals(Verdict.Refused(Refusal.PlainClaim), judge(seen(encrypted, 4, 5, 0), OnHub(plainKeys(2))))
        assertEquals(seen(plainKeys(3), 4, 5, 0), accepted(judge(seen(encrypted, 4, 5, 0), OnHub(plainKeys(3)))).kept)
        val nothing = OnHub(null, List(3) { null }, listOf(0, 0, 0))
        assertEquals(Verdict.Refused(Refusal.Missing), judge(seen(plain, 0, 0, 0), nothing))
        assertNull(accepted(judge(null, nothing)).kept)
        // Content without a key state makes no sense, unless the record refuses it first.
        val lost = nothing.copy(contents = listOf("plain|doc", null, null))
        assertEquals(Verdict.Unreadable, judge(null, lost))
        assertEquals(Verdict.Refused(Refusal.Missing), judge(seen(plain, 0, 0, 0), lost))
    }

    @Test
    fun aKeyEpochBelowTheFloorIsRefused() {
        val floor = Floor(3, listOf(null, null, null))
        for (record in listOf(null, seen(encrypted, 4, 5, 0))) {
            assertEquals(Verdict.Refused(Refusal.Stale), judge(record, OnHub(encrypted), floor))
            assertTrue(judge(record, OnHub(encryptedKeys(3)), floor) is Verdict.Accepted)
            // It also shows that there was a key state.
            val nothing = OnHub(null, List(3) { null }, listOf(0, 0, 0))
            assertEquals(Verdict.Refused(Refusal.Missing), judge(record, nothing, floor))
        }
    }

    @Test
    fun onlyTheSlotsThatAreOlderAreLeftOut() {
        val floors = listOf(Floor.None, Floor(2, listOf(9, null, null)))
        for (older in listOf(setOf(1), setOf(1, 2), setOf(1, 2, 3))) {
            for (epoch in listOf(2L, 3L)) {
                for (floor in floors) {
                    val known = (1..3).map { if (it in older) 7L else 1L }
                    val hub = OnHub(encryptedKeys(epoch), generations = listOf(4, 5, 6))
                    val verdict = accepted(judge(seen(encrypted, known[0], known[1], known[2]), hub, floor))
                    val name = "$older $epoch $floor"
                    assertEquals(name, older, verdict.older)
                    val first = if (floor == Floor.None) 7L else 9L
                    val kept = listOf(first, if (2 in older) 7 else 5, if (3 in older) 7 else 6)
                    assertEquals(name, seen(encryptedKeys(epoch), kept[0], kept[1], kept[2]), verdict.kept)
                }
            }
        }
    }

    @Test
    fun aSlotBelowTheFloorIsOlderWithoutARecordToo() {
        val floor = Floor(2, listOf(null, 6, null))
        for (record in listOf(null, seen(encrypted, 4, 5, 0), seen(encrypted, null, null, null))) {
            val verdict = accepted(judge(record, OnHub(encrypted), floor))
            assertEquals(setOf(2), verdict.older)
            assertEquals(seen(encrypted, 4, 6, 0), verdict.kept)
        }
        // The same generation is not older.
        assertEquals(emptySet<Int>(), accepted(judge(null, OnHub(encrypted), Floor(2, listOf(4, 5, 0)))).older)
    }

    @Test
    fun aSlotIsLeftOutOnceAtMost() {
        var asked = 0
        val stuck =
            judged(null, Floor.None, OnHub(encrypted).list(), null) { _, _ ->
                asked += 1
                Judgement.SlotOlder(minOf(asked, 3))
            }
        assertEquals(Verdict.Unreadable, stuck)
        assertEquals(4, asked)
        val invalid = judged(null, Floor.None, OnHub(encrypted).list(), null) { _, _ -> Judgement.Invalid }
        assertEquals(Verdict.Unreadable, invalid)
    }

    @Test
    fun theChangedPassphraseIsSaidOnlyForAKeyThisDeviceCouldHaveHad() {
        fun read(keys: KeyStateSeen) = FakeEnvelope().keyState(keys) as KeyStateRead.Parsed
        val before = seen(encrypted, 4, 5, 0)
        assertTrue(showsChanged(before, read(encryptedKeys(3)), hasKey = false))
        assertFalse(showsChanged(before, read(encryptedKeys(3)), hasKey = true))
        assertFalse(showsChanged(before, read(encrypted), hasKey = false))
        assertFalse(showsChanged(before, read(encryptedKeys(1)), hasKey = false))
        assertFalse(showsChanged(before, read(plainKeys(3)), hasKey = false))
        assertFalse(showsChanged(seen(plain, 4, 5, 0), read(encryptedKeys(3)), hasKey = false))
        assertFalse(showsChanged(null, read(encryptedKeys(3)), hasKey = false))
        assertFalse(showsChanged(before, null, hasKey = false))
    }

    @Test
    fun aSlotHasToBeWhatTheListSays() {
        val list = OnHub(plain).list()
        val right = OnHub(plain).slot(1)
        val bytes = right.payload
        assertTrue(matches(list, 1, right))
        assertFalse(matches(list, 2, right))
        assertFalse(matches(list, 1, SlotGot(right.seen.copy(number = 2), bytes)))
        assertFalse(matches(list, 1, SlotGot(right.seen.copy(generation = 5), bytes)))
        assertFalse(matches(list, 1, SlotGot(right.seen.copy(keyEpoch = 2), bytes)))
        assertFalse(matches(list, 1, SlotGot(right.seen.copy(empty = true), null)))
        assertFalse(matches(list, 1, SlotGot(right.seen, null)))
        assertFalse(matches(list, 1, SlotGot(right.seen, checkNotNull(bytes) + 0)))
    }

    // The shape of a slot

    @Test
    fun everySlotHasOneShape() {
        val head = DocumentHead("", null, null)
        val open = Opening.Open(head)
        val locked = SlotShape(SlotLook.Locked, EnvelopeState.Unknown)

        fun shape(
            opening: Opening?,
            encrypted: Boolean = false,
            hasKey: Boolean = false,
            older: Boolean = false,
            load: SlotLoad = SlotLoad.Loaded,
        ) = slotShape(older, load, encrypted, hasKey) { checkNotNull(opening) { "it was opened" } }

        for (load in SlotLoad.entries) {
            assertEquals(SlotShape(SlotLook.Older, EnvelopeState.Unknown), shape(null, older = true, load = load))
        }
        assertEquals(SlotShape(SlotLook.LoadFailed, EnvelopeState.Unknown), shape(null, load = SlotLoad.Failed))
        assertEquals(SlotShape(SlotLook.Empty, EnvelopeState.Unknown), shape(null, load = SlotLoad.Empty))

        // The format shows without a key, and stays when the key goes.
        val shown =
            mapOf(
                Opening.NewerEnvelope to SlotShape(SlotLook.NewerFormat, EnvelopeState.NewerVersion),
                Opening.Mismatch to SlotShape(SlotLook.Damaged, EnvelopeState.Fails),
            )
        for ((opening, expected) in shown) {
            for (encrypted in listOf(false, true)) {
                for (hasKey in listOf(false, true)) assertEquals(expected, shape(opening, encrypted, hasKey))
            }
            assertEquals(expected, expected.relocked())
        }

        val byKey =
            mapOf(
                Opening.NotAuthentic to SlotShape(SlotLook.Damaged, EnvelopeState.Fails, byKey = true),
                Opening.NewerDocument to SlotShape(SlotLook.NewerFormat, EnvelopeState.Opens, byKey = true),
                Opening.BadDocument to SlotShape(SlotLook.Damaged, EnvelopeState.Opens, byKey = true),
                open to SlotShape(SlotLook.Open, EnvelopeState.Opens, head, byKey = true),
            )
        for ((opening, expected) in byKey) {
            assertEquals(expected, shape(opening, encrypted = true, hasKey = true))
            assertEquals(locked, shape(opening, encrypted = true, hasKey = false))
            assertEquals(locked, expected.relocked())
            val plain = expected.copy(byKey = false)
            assertEquals(plain, shape(opening))
            assertEquals(plain, plain.relocked())
        }
    }

    @Test
    fun theShapesOfAnAccount() {
        fun looks(
            keys: KeyStateSeen,
            has: KeyStateSeen?,
            vararg contents: String?,
        ): List<SlotLook> {
            val device = device(has)
            device.read(OnHub(keys, contents.toList(), listOf(4, 5, 6)))
            return device.looks
        }
        val open = SlotLook.Open
        assertEquals(listOf(open, open, SlotLook.Empty), looks(plain, null, sealed(plain), sealed(plain), null))
        assertEquals(
            listOf(open, SlotLook.Damaged, SlotLook.NewerFormat),
            looks(encrypted, encrypted, sealed(encrypted), sealed(plain), "newer"),
        )
        assertEquals(
            listOf(SlotLook.Locked, SlotLook.Damaged, SlotLook.NewerFormat),
            looks(encrypted, null, sealed(encrypted), sealed(plain), "newer"),
        )
        assertEquals(
            listOf(SlotLook.Damaged, SlotLook.Damaged, SlotLook.NewerFormat),
            looks(encrypted, encrypted, sealed(encryptedKeys(2, "other")), "junk", "sealed|${encrypted.json}|newer"),
        )
        // A stored key of another key state is no key at all.
        val old = device(encryptedKeys(2, "other"))
        old.read(OnHub(encrypted))
        assertEquals(listOf(SlotLook.Locked, SlotLook.Locked, SlotLook.Empty), old.looks)
        assertFalse(HubVault.SLOT_KEY in old.secrets.files)
        assertTrue(old.last.view!!.locked)
        assertEquals(
            "work",
            device(encrypted)
                .also { it.read(OnHub(encrypted)) }
                .last.view!!
                .shapes[0]
                .head
                ?.slotName,
        )
    }

    // What a reading comes to

    @Test
    fun aListThatFailsSaysWhy() {
        for (why in listOf(Unread.Offline, Unread.Busy, Unread.Unreadable)) {
            val device = device()
            device.port.overviews += Asked.Failed(why)
            device.read()
            device.assertReading(notRead(why))
            assertNull(device.last.view)
            assertEquals(listOf("overview"), device.port.calls)
        }
    }

    @Test
    fun aRefusedListReadsNoSlotAndChangesNothing() {
        val known = seen(encrypted, 4, 5, 0)
        val rows =
            mapOf(
                OnHub(null, List(3) { null }, listOf(0, 0, 0)) to Refusal.Missing,
                OnHub(KeyStateSeen("newer 3"), listOf("newer", null, null)) to Refusal.KeyNewer,
                OnHub(KeyStateSeen("bad 3"), listOf("newer", null, null)) to Refusal.KeyBad,
                OnHub(encryptedKeys(1)) to Refusal.Stale,
                OnHub(plainKeys(2)) to Refusal.PlainClaim,
            )
        for ((hub, why) in rows) {
            val device = device(encrypted, known)
            device.read(OnHub(encrypted))
            val held = device.snapshot()
            device.port.calls.clear()
            device.port.overviews += Asked.Got(hub.list())
            device.read()
            device.assertReading(Reading.Refused(why))
            assertEquals("$why", listOf("overview"), device.port.calls)
            assertEquals("$why", known, device.seen)
            assertTrue("$why", HubVault.SLOT_KEY in device.secrets.files)
            assertTrue("$why", StaleMark.All.all(held::isStale))
        }
    }

    @Test
    fun aSlotThatFailsIsAloneOnlyWhenTheHubWasNotReached() {
        for (why in listOf(Unread.Offline, Unread.Busy)) {
            val device = device()
            device.read(OnHub(plain))
            val held = device.snapshot()
            device.read(OnHub(plain), fails = mapOf(1 to why))
            assertEquals("$why", listOf(SlotLook.LoadFailed, SlotLook.Open, SlotLook.Empty), device.looks)
            assertFalse("$why", held.anyStale(StaleMark.All))
        }
        val device = device()
        device.read(OnHub(plain))
        val held = device.snapshot()
        device.port.answer(OnHub(plain), fails = mapOf(1 to Unread.Unreadable))
        device.read()
        device.assertReading(notRead(Unread.Unreadable))
        assertTrue(StaleMark.All.all(held::isStale))
    }

    @Test
    fun aSlotThatChangedMeanwhileIsReadAgainOnce() {
        val before = OnHub(plain)
        val after = before.copy(generations = listOf(5, 5, 0), revision = 11)
        val device = device()
        device.port.overviews += Asked.Got(before.list())
        device.port.reads += Asked.Got(after.slot(1))
        device.read(after)
        assertEquals(listOf(SlotLook.Open, SlotLook.Open, SlotLook.Empty), device.looks)
        assertEquals(11L, device.snapshot().revision)
        assertFalse(device.snapshot().anyStale(StaleMark.All))

        val held = device.snapshot()
        device.port.calls.clear()
        for (generation in listOf(6L, 7L)) {
            device.port.overviews +=
                Asked.Got(after.list().copy(slots = after.copy(generations = listOf(generation, 5, 0)).list().slots))
            device.port.reads += Asked.Got(after.copy(generations = listOf(generation + 1, 5, 0)).slot(1))
        }
        device.read()
        device.assertReading(notRead(Unread.Unreadable))
        assertEquals(listOf("overview", "readSlot 1", "overview", "readSlot 1"), device.port.calls)
        assertTrue(StaleMark.All.all(held::isStale))
    }

    @Test
    fun anotherAccountIsNotRead() {
        val device = device()
        device.port.overviews += Asked.Got(OnHub(plain, accountId = ACCOUNT_B).list())
        device.read()
        device.assertReading(notRead(Unread.Unreadable))
        assertNull(device.seen)
        assertFalse(ACCOUNT_B in device.remembered.accounts)
    }

    @Test
    fun theRecordIsWrittenBeforeAnySlotIsRead() {
        val device = device(encrypted, seen(plain, 4, 5, 0))
        val atEachSlot = ArrayList<Any?>()
        device.port.during = {
            if (device.port.calls.last() != "overview") atEachSlot += device.written.accounts[ACCOUNT_A]?.seen
        }
        device.port.answer(OnHub(encrypted), fails = mapOf(1 to Unread.Unreadable))
        device.read()
        device.assertReading(notRead(Unread.Unreadable))
        assertEquals(listOf(seen(encrypted, 4, 5, 0)), atEachSlot)
        // A backup of the Hub from before cannot take it back.
        device.port.reads.clear()
        device.port.overviews += Asked.Got(OnHub(plain).list())
        device.read()
        device.assertReading(Reading.Refused(Refusal.Stale))
        assertEquals(seen(encrypted, 4, 5, 0), device.seen)
    }

    @Test
    fun anOldReadingDoesNotTakeBackWhatANewSignInSaw() {
        val old = OnHub(encrypted)
        val newerKeys = encryptedKeys(3)
        val rows =
            listOf(
                old.copy(generations = listOf(8, 9, 0)) to seen(encrypted, 8, 9, 0),
                OnHub(newerKeys) to seen(newerKeys, 4, 5, 0),
            )
        for ((newer, remembered) in rows) {
            val device = device(seen = seen(encrypted, 4, 5, 0))
            device.envelope.duringJudge = {
                device.envelope.duringJudge = {}
                device.account.signOut()
                device.settle()
                device.signInWhole()
                device.read(newer)
                assertEquals(remembered, device.seen)
            }
            device.read(old)
            assertEquals(remembered, device.seen)
            assertEquals(remembered, device.written.accounts[ACCOUNT_A]?.seen)
            assertTrue(device.last.reading is Reading.Accepted)

            // The next start has only the record to judge by.
            val next = device(seen = device.written.accounts[ACCOUNT_A]?.seen)
            next.read(old)
            if (newer.keys == old.keys) {
                assertEquals(listOf(SlotLook.Older, SlotLook.Older, SlotLook.Empty), next.looks)
            } else {
                next.assertReading(Reading.Refused(Refusal.Stale))
            }
            assertEquals(remembered, next.seen)
        }
    }

    /** What an old reading shows, and what a new sign-in reads and unlocks meanwhile. */
    private val oldAndNewer =
        listOf(
            OnHub(plainKeys(3)) to OnHub(encryptedKeys(4)),
            // The record is the same for both, as after the Hub was restored from a backup.
            OnHub(encryptedKeys(2, "other")) to OnHub(encrypted),
        )

    @Test
    fun anOldReadingLeavesTheKeyOfANewSignIn() {
        for ((old, newer) in oldAndNewer) {
            for (signsOut in listOf(true, false)) {
                val row = "${old.keys?.json}, signs out $signsOut"
                val port = FakePort()
                val device = if (signsOut) device() else AccountDevice { it.expired(port = port) }
                if (!signsOut) devices += device
                device.seen = seen(encrypted, 4, 5, 0)
                device.envelope.duringJudge = {
                    device.envelope.duringJudge = {}
                    if (signsOut) device.account.signOut()
                    device.settle()
                    device.signInWhole()
                    device.secrets.replaceFails[HubVault.SLOT_KEY] = failure(Kind.Keystore)
                    device.read(newer)
                    device.unlock("first")
                }
                if (signsOut) {
                    device.read(old)
                } else {
                    // The page says already that the sign-in expired, and its reading still runs.
                    val seat = (device.state as HubState.Expired).seat
                    port.answer(old)
                    seat.submit(Errand()) { with(device.account.reader(seat, device.kit)) { readAccount() } }
                    device.settle()
                }
                val open = listOf(SlotLook.Open, SlotLook.Open, SlotLook.Empty)
                assertEquals(row, open, device.looks)
                assertTrue(row, device.account.notes.value.slotKey.shown)
                assertFalse(row, HubVault.SLOT_KEY in device.secrets.files)
                device.read(newer)
                assertEquals(row, open, device.looks)
                assertEquals(row, 1, device.envelope.unlocks)
                assertTrue(row, device.account.notes.value.slotKey.shown)
            }
        }
    }

    @Test
    fun aReadingThatBeganAfterTheSignOutLeavesTheKeyOfANewSignIn() {
        for ((old, newer) in oldAndNewer) {
            val row = "${old.keys?.json}"
            val device = device(seen = seen(encrypted, 4, 5, 0))
            val seat = device.signedIn.seat
            var judged = false
            device.port.answer(old)
            device.envelope.duringJudge = {
                device.envelope.duringJudge = {}
                judged = true
                assertFalse(row, seat.closed)
                device.settle()
                assertTrue(row, seat.closed)
                device.signInWhole()
                device.secrets.replaceFails[HubVault.SLOT_KEY] = failure(Kind.Keystore)
                device.read(newer)
                device.unlock("first")
            }
            // It waits in the line until the key is deleted, and begins before the seat is closed.
            device.account.read()
            device.account.signOut()
            device.io.run()
            assertFalse(row, seat.closed)
            while (device.line.waiting + device.io.waiting > 0) {
                device.line.run()
                device.io.run()
            }
            device.settle()
            assertTrue(row, judged)

            val open = listOf(SlotLook.Open, SlotLook.Open, SlotLook.Empty)
            assertEquals(row, open, device.looks)
            assertTrue(row, device.account.notes.value.slotKey.shown)
            assertFalse(row, HubVault.SLOT_KEY in device.secrets.files)
            device.read(newer)
            assertEquals(row, open, device.looks)
            assertEquals(row, 1, device.envelope.unlocks)
            assertTrue(row, device.account.notes.value.slotKey.shown)
        }
    }

    @Test
    fun aNewSignInEndsTheKeyOfTheExpiredSeat() {
        val device = AccountDevice { it.expired() }.also { devices += it }
        val seat = (device.state as HubState.Expired).seat
        // The control.
        assertEquals("stored", seat.putKey(seat.keyNumber()) { "stored" })
        device.signInWhole()
        seat.assertKeyOver()
    }

    /** Also a number that is taken now stores no key. */
    private fun HubSeat.assertKeyOver() {
        assertNull(putKey(keyNumber()) { "stored" })
        assertTrue(keyDroppedSince(keyNumberNow()))
    }

    @Test
    fun aReadingThatWasJudgedByAnotherRecordIsNotUsed() {
        val device = device()
        device.read(OnHub(plain))
        val before = device.snapshot()
        device.port.calls.clear()
        val raised = seen(plain, 8, 9, 0)
        device.envelope.duringJudge = { device.seen = raised }
        device.read(OnHub(plain, generations = listOf(6, 7, 0)))
        device.assertReading(notRead(Unread.Unreadable))
        assertEquals(listOf("overview"), device.port.calls)
        assertEquals(raised, device.seen)
        assertTrue(StaleMark.entries.all { before.isStale(it) })
        // The control: judged by the record as it is now.
        device.envelope.duringJudge = {}
        device.port.reads.clear()
        device.read(OnHub(plain, generations = listOf(8, 10, 0)))
        assertEquals(listOf(SlotLook.Open, SlotLook.Open, SlotLook.Empty), device.looks)
        assertEquals(seen(plain, 8, 10, 0), device.seen)
    }

    @Test
    fun aSlotThatOnlyAWriteShowedIsRememberedToo() {
        val device = device()
        device.read(OnHub(plain))
        // What a refused save shows of the slot.
        val shown = SaveAnswer.SlotChanged(slotSeen(1, 6)).observed()
        device.signedIn.seat.submit(Errand()) { saw(shown) }
        device.read(OnHub(plain))
        assertEquals(listOf(SlotLook.Older, SlotLook.Open, SlotLook.Empty), device.looks)
        assertTrue(device.snapshot().slot(1).older)
        assertEquals(seen(plain, 6, 5, 0), device.seen)
        assertEquals(listOf(1, 2, 2), device.envelope.opened)
    }

    @Test
    fun aNewKeyEpochWithOlderSlotsOpensTheOthers() {
        for (older in listOf(setOf(1), setOf(1, 2))) {
            val now = encryptedKeys(3)
            val device = device(now, seen(encrypted, 9, if (2 in older) 9 else 5, 0))
            device.read(OnHub(now, List(3) { sealed(now) }, listOf(4, 6, 1)))
            assertEquals((1..3).map { if (it in older) SlotLook.Older else SlotLook.Open }, device.looks)
            assertEquals(seen(now, 9, if (2 in older) 9 else 6, 1), device.seen)
        }
    }

    @Test
    fun aPassphraseThatWasTurnedOffTakesTheKeyFirst() {
        val device = device(encrypted, seen(encrypted, 4, 5, 0))
        device.read(OnHub(encrypted))
        val key = device.envelope.keys.single()
        assertFalse(key.closed)
        val off = plainKeys(3)
        var before: Any? = null
        device.secrets.deleteFails += HubVault.SLOT_KEY
        device.read(OnHub(off))
        // It could not be deleted, and the reading is accepted all the same.
        assertEquals(listOf(SlotLook.Open, SlotLook.Open, SlotLook.Empty), device.looks)
        assertEquals(seen(off, 4, 5, 0), device.seen)
        assertTrue(key.closed)
        assertFalse(device.account.notes.value.slotKey.shown)
        assertTrue(HubVault.SLOT_KEY in device.secrets.files)
        device.secrets.deleteFails.clear()
        device.port.during = {
            before = before ?: device.secrets.files.keys
                .toSet()
        }
        device.read(OnHub(off))
        assertEquals(setOf(HubVault.LOGIN, HubVault.SLOT_KEY), before)
        assertEquals(setOf(HubVault.LOGIN), device.secrets.files.keys)
    }

    @Test
    fun aSecondReadWhileOneRunsAsksNothing() {
        val device = device()
        device.port.answer(OnHub(plain))
        device.account.read()
        assertTrue(device.signedIn.slots is SlotsState.Loading)
        device.account.read()
        device.settle()
        assertEquals(1, device.port.calls.count { it == "overview" })
        val first = device.last
        device.port.answer(OnHub(plain))
        device.account.read()
        // What was there stays until the new one is.
        assertSame(first, device.signedIn.slots.last)
        device.settle()
        assertNotSame(first, device.last)
        assertNotSame((first.reading as Reading.Accepted).snapshot, device.snapshot())
    }

    @Test
    fun aJobThatFailsIsAReadingThatFailed() {
        val device = device()
        // The Hub has no answer, which throws.
        device.read()
        device.assertReading(notRead(Unread.Unreadable))
        assertEquals(listOf("a job failed: IllegalStateException"), device.logs)
        device.read(OnHub(plain))
        assertEquals(SlotLook.Open, device.looks[0])
    }

    // The ends of a sign-in

    @Test
    fun anExpiredSignInKeepsTheDataKey() {
        for (onSlot in listOf(false, true)) {
            val device = device(encrypted)
            val seat = device.signedIn.seat
            if (onSlot) {
                device.port.answer(OnHub(encrypted), fails = mapOf(1 to Unread.Expired))
            } else {
                device.port.overviews += Asked.Failed(Unread.Expired)
            }
            device.read()
            assertSame(seat, (device.state as HubState.Expired).seat)
            assertTrue(seat.closed)
            assertTrue(HubVault.SLOT_KEY in device.secrets.files)
            assertFalse(device.vault.saveSlotKey(seat.vaultSeat, FINGERPRINT, DATA_KEY))
            assertTrue(device.envelope.keys.none { it.closed })
        }
    }

    @Test
    fun tokensThatCannotBeStoredCloseTheSecrets() {
        val rows =
            mapOf(
                LoginStore.Locked to SecretsWhy.Store,
                LoginStore.Failed to SecretsWhy.Unread,
                null to SecretsWhy.Unread,
            )
        for ((failure, why) in rows) {
            val device = device()
            device.read(OnHub(plain))
            val page = device.last
            device.door.storeFailure = failure
            device.port.overviews += Asked.Failed(Unread.Store)
            device.read()
            val closed = device.state as HubState.SecretsClosed
            assertEquals("$failure", why, closed.why)
            assertNull(closed.under)
            assertSame(page, closed.seated?.slots)
            assertFalse(closed.seated!!.seat.closed)
        }
    }

    @Test
    fun aDataKeyThatCannotBeReadClosesTheSecretsUntilItCan() {
        for ((kind, why) in mapOf(Kind.Keystore to SecretsWhy.Store, Kind.Storage to SecretsWhy.Unread)) {
            val device = device(encrypted, seen(encryptedKeys(1), 4, 5, 0))
            device.secrets.loadFails[HubVault.SLOT_KEY] = failure(kind)
            repeat(2) {
                device.port.overviews += Asked.Got(OnHub(encrypted).list())
                if (it == 0) device.read() else device.account.retry()
                device.settle()
                assertEquals(why, (device.state as HubState.SecretsClosed).why)
            }
            // The sign-in itself cannot be read: nothing is asked.
            val calls = device.port.calls.size
            device.secrets.loadFails[HubVault.LOGIN] = failure(kind)
            device.account.retry()
            device.account.retry()
            device.settle()
            assertEquals(why, (device.state as HubState.SecretsClosed).why)
            assertEquals(calls, device.port.calls.size)

            device.secrets.loadFails.clear()
            device.port.answer(OnHub(encrypted))
            device.account.retry()
            device.settle()
            assertEquals(listOf(SlotLook.Open, SlotLook.Open, SlotLook.Empty), device.looks)
            // The key was changed, and it is here.
            assertFalse(device.account.notes.value.keysChanged)
        }
    }

    @Test
    fun aChangedKeyIsStillSaidAfterTheSecretsWereClosed() {
        val device = device(encryptedKeys(1), seen(encryptedKeys(1), 4, 5, 0))
        device.secrets.loadFails[HubVault.SLOT_KEY] = failure(Kind.Keystore)
        device.port.overviews += Asked.Got(OnHub(encrypted).list())
        device.read()
        device.secrets.loadFails.clear()
        device.port.answer(OnHub(encrypted))
        device.account.retry()
        device.settle()
        assertEquals(SlotLook.Locked, device.looks[0])
        assertTrue(device.account.notes.value.keysChanged)
    }

    @Test
    fun aSignInThatIsGoneFromTheDeviceIsSignedOut() {
        // Found out by the reading itself.
        val device = device(encrypted)
        device.secrets.loadFails[HubVault.SLOT_KEY] = failure(Kind.KeyInvalidated)
        device.port.overviews += Asked.Got(OnHub(encrypted).list())
        val seat = device.signedIn.seat
        device.read()
        device.assertLost(seat)
        assertEquals(emptySet<String>(), device.secrets.files.keys)

        // Found out by trying again: the Keystore key is gone, or only the file is damaged.
        for (kind in listOf(Kind.KeyMissing, Kind.Unauthentic)) {
            val other = device(encrypted)
            other.read(OnHub(encrypted))
            other.port.overviews += Asked.Failed(Unread.Store)
            val its = other.signedIn.seat
            other.read()
            other.secrets.loadFails[HubVault.LOGIN] = failure(kind)
            other.account.retry()
            other.settle()
            other.assertLost(its)
            assertEquals("$kind", kind == Kind.Unauthentic, HubVault.SLOT_KEY in other.secrets.files)
            assertTrue("$kind", other.envelope.keys.all { it.closed })
        }
    }

    private fun AccountDevice.assertLost(seat: HubSeat) {
        assertEquals(emptySet<SignOutNotice>(), (state as HubState.SignedOut).after)
        assertTrue(seat.closed)
        seat.assertKeyOver()
        assertEquals(0, door.signOuts)
        assertEquals(1, door.closedSessions)
    }

    // A sign-out while the account is being read

    @Test
    fun aReadingThatEndsDuringASignOutIsThereAfterIt() {
        val device = device(encrypted)
        device.port.answer(OnHub(encrypted))
        device.account.read()
        device.secrets.deleteFails += HubVault.SLOT_KEY
        device.port.during = { if (device.port.calls.last() == "readSlot 1") device.account.signOut() }
        device.settle()
        assertTrue((device.state as HubState.SigningOut).failed)
        device.account.cancelSignOut()
        assertEquals(listOf(SlotLook.Open, SlotLook.Open, SlotLook.Empty), device.looks)
    }

    @Test
    fun aSignOutThatStopsHalfwayLocksTheSlots() {
        val device = device(encrypted)
        device.read(OnHub(encrypted, listOf(sealed(encrypted), sealed(plain), null)))
        assertEquals(listOf(SlotLook.Open, SlotLook.Damaged, SlotLook.Empty), device.looks)
        device.secrets.deleteFails += HubVault.LOGIN
        device.account.signOut()
        device.settle()
        assertTrue((device.state as HubState.SigningOut).failed)
        assertTrue(device.envelope.keys.all { it.closed })
        device.account.cancelSignOut()
        assertEquals(listOf(SlotLook.Locked, SlotLook.Damaged, SlotLook.Empty), device.looks)
        assertTrue(device.last.view!!.locked)
        // The control: with the key still there nothing is locked.
        device.unlock("first")
        assertEquals(SlotLook.Open, device.looks[0])
        device.secrets.deleteFails.clear()
        device.secrets.deleteFails += HubVault.SLOT_KEY
        device.account.signOut()
        device.settle()
        device.account.cancelSignOut()
        assertEquals(SlotLook.Open, device.looks[0])
    }

    @Test
    fun slotsThatWereOpenedBeforeTheKeyWentAreLocked() {
        val device = device(encrypted)
        device.port.answer(OnHub(encrypted))
        device.account.read()
        device.secrets.deleteFails += HubVault.LOGIN
        // The sign-out begins while the slots are being opened, and ends after they are shown.
        device.envelope.duringOpen = {
            if (device.state is HubState.SignedIn) device.account.signOut()
        }
        device.settle()
        device.account.cancelSignOut()
        assertEquals(listOf(SlotLook.Locked, SlotLook.Locked, SlotLook.Empty), device.looks)
    }

    // Forgetting

    @Test
    fun forgettingDeletesTheKeyFirstAndReadsAgain() {
        val old = OnHub(encryptedKeys(1))
        val device = device(encrypted, seen(encrypted, 4, 5, 0))
        device.read(OnHub(encrypted))
        device.port.overviews += Asked.Got(old.list())
        device.read()
        device.assertReading(Reading.Refused(Refusal.Stale))

        device.secrets.deleteFails += HubVault.SLOT_KEY
        device.account.forgetSeen()
        device.settle()
        device.assertReading(Reading.Refused(Refusal.Stale))
        assertEquals(seen(encrypted, 4, 5, 0), device.seen)
        assertTrue(device.envelope.keys.none { it.closed })
        assertEquals(Floor(2, listOf(4, 5, null)), device.signedIn.seat.floor())

        device.secrets.deleteFails.clear()
        val key = UnconfirmedKey("0".repeat(64), 1, 1)
        device.remembered = HubRecord(accounts = mapOf(ACCOUNT_A to HubAccountRecord(device.seen, listOf(key))))
        device.port.answer(old)
        device.account.forgetSeen()
        device.settle()
        assertEquals(listOf(SlotLook.Locked, SlotLook.Locked, SlotLook.Empty), device.looks)
        assertEquals(seen(encryptedKeys(1), 4, 5, 0), device.seen)
        assertEquals(listOf(key), device.remembered.accounts[ACCOUNT_A]?.newKeys)
        assertFalse(HubVault.SLOT_KEY in device.secrets.files)
        assertTrue(device.envelope.keys.all { it.closed })
        assertEquals(
            1L,
            device.signedIn.seat
                .floor()
                .keyEpoch,
        )
    }

    /** A device that remembers [encrypted] and was shown an older state. */
    private fun refusing(): AccountDevice {
        val device = device(encrypted, seen(encrypted, 4, 5, 0))
        device.read(OnHub(encrypted))
        device.port.overviews += Asked.Got(OnHub(encryptedKeys(1)).list())
        device.read()
        device.assertReading(Reading.Refused(Refusal.Stale))
        return device
    }

    @Test
    fun forgettingLeavesWhatANewSignInSaw() {
        val device = refusing()
        val seat = device.signedIn.seat
        val newer = encryptedKeys(3)
        device.beforeRecord = {
            device.beforeRecord = {}
            assertFalse(HubVault.SLOT_KEY in device.secrets.files)
            device.account.signOut()
            device.settle()
            device.signInWhole()
            device.read(OnHub(newer))
            assertEquals(seen(newer, 4, 5, 0), device.seen)
        }
        device.account.forgetSeen()
        device.settle()
        assertNotSame(seat, device.signedIn.seat)
        assertEquals(seen(newer, 4, 5, 0), device.seen)
        assertEquals(seen(newer, 4, 5, 0), device.written.accounts[ACCOUNT_A]?.seen)
        assertEquals(Floor(2, listOf(4, 5, null)), seat.floor())
    }

    @Test
    fun aSeatThatOwnsNothingForgetsNothing() {
        for (ends in listOf("writing ended", "signed out", "taken over")) {
            val device = refusing()
            val seat = device.signedIn.seat
            val end =
                seat.submit(Errand()) {
                    when (ends) {
                        "writing ended" -> device.vault.close(seat.vaultSeat)
                        "signed out" -> device.vault.signOut(seat.vaultSeat)
                        else -> device.vault.saveLogin(device.vault.newSeat(), ACCOUNT_A, "new-token".toByteArray())
                    }
                    with(device.account.reader(seat, device.kit)) { forgetAccount() }
                }
            device.settle()
            assertTrue(ends, end.isCompleted)
            // A seat whose writing ended still owns its files, so that one is the control.
            val forgets = ends == "writing ended"
            assertEquals(ends, Ended.Done(forgets), runBlocking { end.await() })
            assertEquals(ends, if (forgets) null else seen(encrypted, 4, 5, 0), device.seen)
            assertEquals(ends, device.seen, device.written.accounts[ACCOUNT_A]?.seen)
            assertEquals(ends, if (forgets) Floor.None else Floor(2, listOf(4, 5, null)), seat.floor())
            assertEquals(ends, forgets, device.envelope.keys.all { it.closed })
        }
    }

    @Test
    fun onlyAnOlderStateIsForgotten() {
        val rows =
            mapOf(
                OnHub(encrypted) to false,
                OnHub(encrypted, generations = listOf(3, 5, 0)) to true,
                OnHub(encryptedKeys(1)) to true,
                OnHub(null, List(3) { null }, listOf(0, 0, 0)) to true,
                OnHub(plainKeys(2)) to false,
                OnHub(KeyStateSeen("newer 3")) to false,
                OnHub(KeyStateSeen("bad 3")) to false,
            )
        for ((hub, forgets) in rows) {
            val device = device(null, seen(encrypted, 4, 5, 0))
            device.read(hub)
            device.port.overviews.clear()
            device.port.reads.clear()
            device.port.calls.clear()
            device.port.answer(hub)
            device.account.forgetSeen()
            device.settle()
            assertEquals("$hub", forgets, "overview" in device.port.calls)
            if (forgets) assertTrue("$hub", device.last.reading is Reading.Accepted)
        }
        val offline = device()
        offline.port.overviews += Asked.Failed(Unread.Offline)
        offline.read()
        offline.account.forgetSeen()
        offline.settle()
        assertEquals(1, offline.port.calls.size)
    }

    @Test
    fun noTextShowsTheAccountTheNamesOrTheKeys() {
        val device = device(encrypted, seen(encrypted, 9, 5, 0))
        device.read(OnHub(encrypted, List(3) { sealed(encrypted, "conspicuous") }, listOf(9, 5, 0)))
        val view = checkNotNull(device.last.view)
        val got = OnHub(encrypted).slot(1)
        val texts =
            listOf(
                device.state,
                device.last,
                device.last.reading,
                view,
                view.snapshot,
                device.account.notes.value,
                got,
            ) +
                view.shapes + view.shapes.map { it.head } + SlotsState.Loading(device.last) + Asked.Got(got) +
                HubState.SecretsClosed(SecretsWhy.Store, null, device.signedIn) + device.remembered +
                HubState.SigningOut(device.signedIn, failed = true)
        for (text in texts.map { "$it" }) {
            for (hidden in listOf(ACCOUNT_A, "conspicuous", "phone", "first")) assertFalse(text, hidden in text)
        }
        assertEquals("conspicuous", view.shapes[1].head?.slotName)
    }
}
