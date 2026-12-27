package dev.tasty.android.hub

import dev.tasty.android.net.KeyVaultException.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_account.DeviceRecord

/**
 * A new sign-in that the device could not keep, from each page it can start from: the signed-out one,
 * the one of a sign-in that expired, and the one that asks to confirm a change. And the data key of the
 * slots that could not be kept.
 */
class HubUnsavedKeyTest {
    private enum class From { SignedOut, Expired, Unconfirmed }

    private val devices = ArrayList<AccountDevice>()

    @After
    fun end() = devices.forEach { it.end() }

    /** A device on the page [from], with a data key of [ACCOUNT_A] on it. */
    private fun device(from: From): AccountDevice {
        val device =
            if (from == From.SignedOut) {
                val secrets = Secrets()
                secrets.files[HubVault.SLOT_KEY] = HubSecretLayout.slotKey(ACCOUNT_A, FINGERPRINT, DATA_KEY)
                AccountDevice(secrets).open()
            } else {
                AccountDevice { it.expired() }
            }
        devices += device
        device.secrets.changes.clear()
        return device
    }

    private fun AccountDevice.signInFrom(from: From) {
        signIn(if (from == From.Unconfirmed) Confirming(ACCOUNT_A, UnsureWhat.SlotSave) else null)
        callback()
        settle()
    }

    /** The page [from] is there again, and says only that the sign-in was not kept. */
    private fun AccountDevice.assertNotKept(from: From) {
        val page = state as HubState.Start
        assertEquals("$from", LoginNotice.NotKept, page.notice)
        assertEquals("$from", from != From.SignedOut, page is HubState.Expired)
        assertEquals("$from", 1, door.revokes)
        assertEquals("$from", 1, opened.size)
    }

    private fun Secrets.copied() = files.mapValues { it.value.toList() }

    @Test
    fun aSignInThatCannotBeWrittenIsGivenUp() {
        for (from in From.entries) {
            for (kind in listOf(Kind.Keystore, Kind.Storage)) {
                val device = device(from)
                val before = device.secrets.copied()
                device.secrets.replaceFails[HubVault.LOGIN] = failure(kind)
                val seen = device.seen { signInFrom(from) }
                device.assertNotKept(from)
                assertEquals("$from $kind", before, device.secrets.copied())
                assertTrue("$from $kind", seen.none { it is HubState.SecretsClosed })
            }
        }
    }

    @Test
    fun aSignInThatCannotDeleteTheKeyOfAnotherAccountIsGivenUp() {
        // The page that asks to confirm lets no other account come this far.
        for (from in listOf(From.SignedOut, From.Expired)) {
            val device = device(from)
            val before = device.secrets.copied()
            device.door.approves = ACCOUNT_B
            device.secrets.deleteFails += HubVault.SLOT_KEY
            val seen = device.seen { signInFrom(from) }
            device.assertNotKept(from)
            assertEquals("$from", before, device.secrets.copied())
            assertTrue("$from", seen.none { it is HubState.SecretsClosed })
        }
    }

    @Test
    fun aKeyThatCannotBeReadIsReadAgainBeforeThePageComesBack() {
        for (from in From.entries) {
            for ((kind, why) in mapOf(Kind.Keystore to SecretsWhy.Store, Kind.Storage to SecretsWhy.Unread)) {
                val device = device(from)
                val before = device.secrets.copied()
                val under = device.state
                device.secrets.loadFails[HubVault.SLOT_KEY] = failure(kind)
                device.signInFrom(from)
                repeat(2) {
                    val closed = device.state as HubState.SecretsClosed
                    assertEquals("$from $kind", why, closed.why)
                    if (under is HubState.Expired) assertSame(under.seat, (closed.under as HubState.Expired).seat)
                    assertEquals("$from $kind", 1, device.door.revokes)
                    assertEquals("$from $kind", before, device.secrets.copied())
                    device.account.retry()
                    device.settle()
                }
                device.secrets.loadFails.clear()
                device.account.retry()
                device.settle()
                device.assertNotKept(from)
                assertEquals("$from $kind", before, device.secrets.copied())
            }
        }
    }

    @Test
    fun theReasonOnTheScreenIsTheLastOne() {
        val device = device(From.SignedOut)
        device.secrets.loadFails[HubVault.SLOT_KEY] = failure(Kind.Keystore)
        device.signInFrom(From.SignedOut)
        device.secrets.loadFails[HubVault.SLOT_KEY] = failure(Kind.Storage)
        device.account.retry()
        device.settle()
        assertEquals(SecretsWhy.Unread, (device.state as HubState.SecretsClosed).why)
    }

    @Test
    fun aKeyThatIsLostByThenIsNotInTheWayEither() {
        for (from in From.entries) {
            for (kind in listOf(Kind.Unauthentic, Kind.KeyInvalidated)) {
                val device = device(from)
                device.secrets.loadFails[HubVault.SLOT_KEY] = failure(Kind.Keystore)
                device.signInFrom(from)
                device.secrets.loadFails[HubVault.SLOT_KEY] = failure(kind)
                device.account.retry()
                device.settle()
                device.assertNotKept(from)
                assertTrue("$from $kind", HubVault.SLOT_KEY !in device.secrets.files)
            }
        }
    }

    @Test
    fun aProcessThatStartsAgainSaysNothing() {
        for (from in From.entries) {
            val device = device(from)
            device.secrets.loadFails[HubVault.SLOT_KEY] = failure(Kind.Keystore)
            device.signInFrom(from)
            device.secrets.loadFails.clear()
            val next = AccountDevice(device.secrets).also { devices += it }.open()
            // The sign-in that expired left its file here, so the next start finds out again.
            if (from == From.SignedOut) {
                assertNull((next.state as HubState.SignedOut).notice)
            } else {
                assertTrue(next.state is HubState.SignedIn)
            }
        }
    }

    // The data key of the slots

    private val keys = encryptedKeys(2)

    /** A device that is signed in and read an account that [keys] encrypt, which it remembers as [seen]. */
    private fun reader(
        seen: DeviceRecord? = null,
        secrets: Secrets = signedInFiles(),
    ): AccountDevice {
        val device = AccountDevice(secrets).also { devices += it }
        device.seen = seen
        device.open()
        device.read(OnHub(keys))
        return device
    }

    private val AccountDevice.notes: HubNotes
        get() = account.notes.value

    /** [reader] after the passphrase opened the slots and the key could not be written. */
    private fun unsaved(seen: DeviceRecord? = null): AccountDevice {
        val device = reader(seen)
        device.secrets.replaceFails[HubVault.SLOT_KEY] = failure(Kind.Keystore)
        device.unlock("first")
        assertEquals(SlotLook.Open, device.looks[0])
        assertTrue(device.notes.slotKey.shown)
        return device
    }

    /** The process ends, and the app starts again with what is on the device. */
    private fun AccountDevice.startedAgain(): AccountDevice {
        val next = AccountDevice(secrets).also { devices += it }
        secrets.replaceFails.clear()
        next.remembered = written
        next.written = written
        next.open()
        next.read(OnHub(keys))
        return next
    }

    @Test
    fun theMarkFollowsTheWritesAndTheUser() {
        val failed = UnsavedMark().afterWrite(false)
        assertTrue(failed.shown)
        assertTrue(failed.afterWrite(false).shown)
        assertFalse(failed.afterWrite(true).shown)
        val closed = failed.closed()
        assertFalse(closed.shown)
        assertTrue(closed.failing)
        assertFalse(closed.afterWrite(false).shown)
        assertTrue(closed.afterWrite(true).afterWrite(false).shown)
        // There was nothing to close.
        assertTrue(UnsavedMark().closed().afterWrite(false).shown)
    }

    @Test
    fun aKeyThatCannotBeWrittenIsWrittenByTheNextReading() {
        val device = unsaved()
        device.read(OnHub(keys))
        assertTrue(device.notes.slotKey.shown)
        assertEquals(SlotLook.Open, device.looks[0])
        assertFalse(HubVault.SLOT_KEY in device.secrets.files)
        device.secrets.replaceFails.clear()
        device.read(OnHub(keys))
        assertFalse(device.notes.slotKey.failing)
        assertTrue(HubVault.SLOT_KEY in device.secrets.files)
        // It is not written again once it is there.
        device.secrets.changes.clear()
        device.read(OnHub(keys))
        assertEquals(emptyList<String>(), device.secrets.changes)
        assertEquals(1, device.envelope.unlocks)
    }

    @Test
    fun aClosedNoteStaysClosedUntilAWriteWorked() {
        val device = unsaved()
        device.account.closeNote(UnsavedNote.SlotKey)
        device.read(OnHub(keys))
        assertFalse(device.notes.slotKey.shown)
        assertTrue(device.notes.slotKey.failing)
        device.secrets.replaceFails.clear()
        device.read(OnHub(keys))
        assertTrue(HubVault.SLOT_KEY in device.secrets.files)
        device.secrets.replaceFails[HubVault.SLOT_KEY] = failure(Kind.Storage)
        val newer = encryptedKeys(3, "second")
        device.read(OnHub(newer))
        device.unlock("second")
        assertTrue(device.notes.slotKey.shown)
    }

    @Test
    fun theNoteGoesWithTheKeyInMemory() {
        val ends =
            mapOf<String, (AccountDevice) -> Unit>(
                "signed out" to {
                    it.account.signOut()
                    it.settle()
                },
                "turned off" to { it.read(OnHub(plainKeys(3))) },
                "another key" to { it.read(OnHub(encryptedKeys(3))) },
            )
        for ((name, end) in ends) {
            val device = unsaved()
            end(device)
            assertFalse(name, device.notes.slotKey.failing)
            assertTrue(name, device.envelope.keys.all { it.closed })
        }
        // The control.
        val device = unsaved()
        device.port.overviews += Asked.Failed(Unread.Offline)
        device.read()
        assertTrue(device.notes.slotKey.shown)
    }

    /** Whether a thread holds the lock of the data key of [seat]: another one has to wait for it. */
    private fun keyLockHeld(seat: HubSeat): Boolean {
        val other = Thread { seat.keyNumber() }.also { it.start() }
        while (true) {
            when (other.state) {
                Thread.State.BLOCKED -> return true
                Thread.State.TERMINATED -> return false
                else -> Thread.yield()
            }
        }
    }

    /** Whether the lock of the data key was held at each change of its mark that [act] leads to. */
    private fun AccountDevice.heldAtEachChange(act: () -> Unit): List<Boolean> {
        val seat = signedIn.seat
        val held = ArrayList<Boolean>()
        // Unconfined runs it inside the change, on the thread that makes it.
        val watching =
            scope.launch(Dispatchers.Unconfined) {
                account.notes
                    .map { it.slotKey }
                    .distinctUntilChanged()
                    .drop(1)
                    .collect { held += keyLockHeld(seat) }
            }
        act()
        watching.cancel()
        return held
    }

    private fun AccountDevice.assertNothingAfterSignOut() {
        account.signOut()
        settle()
        assertTrue(state is HubState.SignedOut)
        assertFalse(notes.slotKey.failing)
        assertFalse(notes.slotKey.shown)
        assertTrue(envelope.keys.all { it.closed })
    }

    /** A sign-out deletes both under the same lock, so it cannot come between the key and its mark. */
    @Test
    fun theMarkOfTheKeyChangesUnderTheLockOfTheKey() {
        val typed = reader()
        typed.secrets.replaceFails[HubVault.SLOT_KEY] = failure(Kind.Keystore)
        assertEquals(listOf(true), typed.heldAtEachChange { typed.unlock("first") })
        assertTrue(typed.notes.slotKey.shown)
        typed.assertNothingAfterSignOut()

        // A write that fails again changes nothing, so the one that works shows where the mark changes.
        val again = unsaved()
        again.secrets.replaceFails.clear()
        assertEquals(listOf(true), again.heldAtEachChange { again.read(OnHub(keys)) })
        assertFalse(again.notes.slotKey.failing)

        val failing = unsaved()
        failing.read(OnHub(keys))
        assertTrue(failing.notes.slotKey.shown)
        failing.assertNothingAfterSignOut()
    }

    @Test
    fun aKeyOfAnotherKeyStateIsNotWrittenAgain() {
        val device = unsaved()
        device.secrets.replaceFails.clear()
        device.secrets.changes.clear()
        // The same epoch, as after the Hub was restored from a backup.
        device.read(OnHub(encryptedKeys(2, "other")))
        assertEquals(SlotLook.Locked, device.looks[0])
        assertEquals(emptyList<String>(), device.secrets.changes)
    }

    @Test
    fun aSignInThatExpiredLeavesTheWritingToTheNextOne() {
        val device = unsaved()
        device.port.overviews += Asked.Failed(Unread.Expired)
        device.read()
        device.secrets.replaceFails.clear()
        assertTrue(device.notes.slotKey.shown)
        device.signInWhole()
        assertTrue(device.notes.slotKey.shown)
        assertFalse(HubVault.SLOT_KEY in device.secrets.files)
        device.read(OnHub(keys))
        assertEquals(SlotLook.Open, device.looks[0])
        assertFalse(device.notes.slotKey.failing)
        assertTrue(HubVault.SLOT_KEY in device.secrets.files)
        assertEquals(1, device.envelope.unlocks)
    }

    @Test
    fun anOldKeyThatCannotBeDeletedIsInTheWayOfTheNewOne() {
        val device = reader(secrets = signedInFiles(encryptedKeys(1)).also { it.deleteFails += HubVault.SLOT_KEY })
        assertEquals(SlotLook.Locked, device.looks[0])
        // That alone is not said.
        assertFalse(device.notes.slotKey.failing)
        device.unlock("first")
        assertEquals(SlotLook.Open, device.looks[0])
        assertTrue(device.notes.slotKey.shown)
        device.secrets.deleteFails.clear()
        device.read(OnHub(keys))
        assertFalse(device.notes.slotKey.failing)
        val stored = checkNotNull(HubSecretLayout.slotKey(device.secrets.files.getValue(HubVault.SLOT_KEY)))
        assertTrue(stored.isFor(ACCOUNT_A, fingerprintOf(keys)))
    }

    @Test
    fun aRecordThatCannotBeWrittenIsSaidBesideTheKey() {
        val device = AccountDevice(signedInFiles()).also { devices += it }.open()
        device.recordFails = true
        device.secrets.replaceFails[HubVault.SLOT_KEY] = failure(Kind.Keystore)
        device.read(OnHub(keys))
        assertTrue(device.notes.record.shown)
        assertFalse(device.notes.slotKey.shown)
        device.unlock("first")
        assertTrue(device.notes.record.shown && device.notes.slotKey.shown)
        device.account.closeNote(UnsavedNote.Record)
        assertFalse(device.notes.record.shown)
        assertTrue(device.notes.slotKey.shown)
        device.recordFails = false
        // The record did not change, and is written all the same.
        device.read(OnHub(keys))
        assertEquals(seen(keys, 4, 5, 0), device.written.accounts[ACCOUNT_A]?.seen)
        assertFalse(device.notes.record.failing)
        assertTrue(device.notes.slotKey.shown)
    }

    @Test
    fun aProcessThatEndsBeforeTheKeyWasWrittenAsksForThePassphrase() {
        /** What the next start remembers, when the record could not be written either. */
        fun changed(
            remembered: DeviceRecord?,
            recordFails: Boolean,
        ): Boolean {
            val device = AccountDevice(signedInFiles()).also { devices += it }
            device.seen = remembered
            device.recordFails = recordFails
            device.open()
            device.read(OnHub(keys))
            device.secrets.replaceFails[HubVault.SLOT_KEY] = failure(Kind.Keystore)
            device.unlock("first")
            assertEquals(SlotLook.Open, device.looks[0])
            assertFalse(device.notes.keysChanged)
            val next = device.startedAgain()
            assertEquals(SlotLook.Locked, next.looks[0])
            assertFalse(next.notes.slotKey.failing)
            return next.notes.keysChanged
        }
        val encrypted = seen(encryptedKeys(1), 4, 5, 0)
        val plain = seen(plainKeys(1), 4, 5, 0)
        assertFalse(changed(encrypted, recordFails = false))
        assertTrue(changed(encrypted, recordFails = true))
        assertFalse(changed(plain, recordFails = true))
        assertFalse(changed(null, recordFails = true))
    }

    @Test
    fun aChangedKeyIsSaidUntilTheSlotsAreOpenOrNotEncrypted() {
        for (next in listOf("unlocked", "turned off")) {
            // This device never had the key before either.
            val device = reader(seen(encryptedKeys(1), 4, 5, 0))
            assertTrue(next, device.notes.keysChanged)
            device.read(OnHub(keys))
            assertTrue(next, device.notes.keysChanged)
            if (next == "unlocked") device.unlock("first") else device.read(OnHub(plainKeys(3)))
            assertFalse(next, device.notes.keysChanged)
        }
        // The same sign-in keeps saying it after it expired; another account does not hear it.
        for (account in listOf(ACCOUNT_A, ACCOUNT_B)) {
            val device = reader(seen(encryptedKeys(1), 4, 5, 0))
            device.port.overviews += Asked.Failed(Unread.Expired)
            device.read()
            device.door.approves = account
            device.signInWhole()
            assertEquals(account, account == ACCOUNT_A, device.notes.keysChanged)
        }
    }

    /** The states that [act] leads through, one for each step. */
    private fun AccountDevice.seen(act: AccountDevice.() -> Unit): List<HubState> {
        val states = ArrayList<HubState>()
        door.duringStart = { states += state }
        act()
        return states + state
    }
}
