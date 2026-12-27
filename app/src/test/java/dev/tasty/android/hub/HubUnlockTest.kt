package dev.tasty.android.hub

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Opening the slots with the passphrase, and when it is asked for. */
class HubUnlockTest {
    private val devices = ArrayList<AccountDevice>()

    @After
    fun end() = devices.forEach { it.end() }

    private val keys = encryptedKeys(2)
    private val hub = OnHub(keys)

    private val open = listOf(SlotLook.Open, SlotLook.Open, SlotLook.Empty)
    private val locked = listOf(SlotLook.Locked, SlotLook.Locked, SlotLook.Empty)

    /** A device that read [hub], with the data key of [has]. */
    private fun device(has: KeyStateSeen? = null): AccountDevice {
        val device = AccountDevice(signedInFiles(has)).also { devices += it }.open()
        device.read(hub)
        device.port.calls.clear()
        return device
    }

    @Test
    fun theRightPassphraseOpensWhatWasRead() {
        val device = device()
        assertEquals(locked, device.looks)
        val typed = "first".toCharArray()
        device.account.unlock(typed)
        assertTrue(typed.all { it == '\u0000' })
        assertEquals(UnlockStage.Working, device.signedIn.unlock)
        // A second tap does nothing.
        device.account.unlock("other".toCharArray())
        device.settle()
        assertEquals(UnlockStage.None, device.signedIn.unlock)
        assertEquals(open, device.looks)
        assertEquals(1, device.envelope.unlocks)
        assertEquals(emptyList<String>(), device.port.calls)
        assertTrue(device.envelope.typed.all { bytes -> bytes.all { it == 0.toByte() } })
        // It is on the device for the next start.
        val stored = checkNotNull(HubSecretLayout.slotKey(device.secrets.files.getValue(HubVault.SLOT_KEY)))
        assertTrue(stored.isFor(ACCOUNT_A, fingerprintOf(keys)))
        assertArrayEquals(dataKeyOf(keys), stored.key)
        assertFalse(device.account.notes.value.slotKey.shown)
    }

    @Test
    fun aPassphraseThatDoesNotOpenLeavesEverything() {
        val device = device()
        device.unlock("wrong")
        assertEquals(UnlockStage.Wrong, device.signedIn.unlock)
        device.envelope.noMemory = true
        device.unlock("first")
        assertEquals(UnlockStage.NoMemory, device.signedIn.unlock)
        device.envelope.noMemory = false
        device.envelope.duringUnlock = { error("asked for by the test") }
        device.unlock("first")
        assertEquals(UnlockStage.Failed, device.signedIn.unlock)
        assertEquals(locked, device.looks)
        assertFalse(HubVault.SLOT_KEY in device.secrets.files)
        // The control.
        device.envelope.duringUnlock = {}
        device.unlock("first")
        assertEquals(open, device.looks)
        assertTrue(device.envelope.typed.all { bytes -> bytes.all { it == 0.toByte() } })
    }

    @Test
    fun aSignOutDuringTheComputationKeepsNoKey() {
        val device = device()
        device.envelope.duringUnlock = {
            device.account.signOut()
            // Only the sign-out, on another thread.
            device.io.run()
        }
        device.unlock("first")
        assertTrue(device.state is HubState.SignedOut)
        assertFalse(HubVault.SLOT_KEY in device.secrets.files)
        assertTrue(
            device.envelope.keys
                .single()
                .closed,
        )
    }

    @Test
    fun aPassphraseThatWaitedDuringASignOutBringsNoKeyBack() {
        val device = device()
        device.port.answer(hub)
        device.account.read()
        device.account.unlock("first".toCharArray())
        // The reading has the line and waits for the Hub.
        device.line.run()
        device.secrets.deleteFails += HubVault.LOGIN
        device.account.signOut()
        device.io.run()
        device.main.run()
        assertTrue((device.state as HubState.SigningOut).failed)
        assertEquals(listOf("overview"), device.port.calls)
        assertEquals(0, device.envelope.unlocks)

        device.settle()
        val stopped = device.state as HubState.SigningOut
        assertTrue(stopped.failed)
        val below = stopped.under as HubState.SignedIn
        assertEquals(
            locked,
            below.slots.last
                ?.view
                ?.shapes
                ?.map { it.look },
        )
        assertEquals(UnlockStage.Failed, below.unlock)
        assertFalse(HubVault.SLOT_KEY in device.secrets.files)
        assertTrue(device.envelope.keys.all { it.closed })
        assertEquals(0, device.envelope.unlocks)

        device.account.cancelSignOut()
        assertEquals(locked, device.looks)
        device.unlock("first")
        assertEquals(open, device.looks)
        assertTrue(HubVault.SLOT_KEY in device.secrets.files)
    }

    @Test
    fun twoSignInsNeverComputeAtTheSameTime() {
        val device = device()
        var once = true
        device.envelope.duringUnlock = {
            if (once) {
                once = false
                device.account.signOut()
                device.settle()
                device.signInWhole()
                device.read(hub)
                device.unlock("first")
                assertEquals(UnlockStage.Working, device.signedIn.unlock)
                assertEquals(1, device.envelope.unlocks)
            }
        }
        device.unlock("first")
        assertEquals(2, device.envelope.unlocks)
        assertEquals(1, device.envelope.most)
        assertEquals(open, device.looks)
    }

    @Test
    fun aNewerKeyThatIsReadWhileTheUserTypesIsTheOneThatIsUnlocked() {
        val device = device()
        device.unlock("wrong")
        val newer = encryptedKeys(3, "second")
        device.read(OnHub(newer))
        assertEquals(UnlockStage.Wrong, device.signedIn.unlock)
        assertTrue(device.account.notes.value.keysChanged)
        device.unlock("first")
        assertEquals(UnlockStage.Wrong, device.signedIn.unlock)
        device.unlock("second")
        assertEquals(open, device.looks)
        assertFalse(device.account.notes.value.keysChanged)
    }

    @Test
    fun aReadingBeforeTheComputationInTheLineCounts() {
        val device = device()
        val newer = encryptedKeys(3, "second")
        device.port.answer(OnHub(newer))
        device.account.read()
        device.unlock("second")
        assertEquals(open, device.looks)
        assertEquals(UnlockStage.None, device.signedIn.unlock)
    }

    @Test
    fun nothingIsComputedWhenNoPassphraseIsNeededAnyMore() {
        // The passphrase was turned off, read before the button and in the line before it.
        for (inLine in listOf(false, true)) {
            val device = device()
            device.port.answer(OnHub(plainKeys(3)))
            device.account.read()
            if (!inLine) device.settle()
            device.unlock("first")
            assertEquals(0, device.envelope.unlocks)
            assertEquals(UnlockStage.None, device.signedIn.unlock)
            assertEquals(open, device.looks)
        }
        // Another window opened the slots.
        val device = device()
        device.unlock("first")
        device.unlock("first")
        assertEquals(1, device.envelope.unlocks)
        assertEquals(open, device.looks)
    }

    /** Devices whose slots are open: one went on with a stored sign-in, the other signed in itself. */
    private val signedInDevices =
        mapOf(
            "restored" to { device(keys) },
            "signed in" to {
                val device = AccountDevice().also { devices += it }.open()
                device.signInWhole()
                device.read(hub)
                device.unlock("first")
                device
            },
        )

    @Test
    fun aPassphraseIsAskedForAfterASignOut() {
        for ((kind, start) in signedInDevices) {
            val device = start()
            assertEquals(kind, open, device.looks)
            device.account.signOut()
            device.settle()
            device.signInWhole()
            device.read(hub)
            assertEquals(kind, locked, device.looks)
        }
    }

    @Test
    fun aPassphraseIsAskedForAfterAnExpiredSignInOnlyWithASignOut() {
        for ((kind, start) in signedInDevices) {
            for (loginGone in listOf(true, false)) {
                for (signsOut in listOf(true, false)) {
                    val row = "$kind, login gone $loginGone, signs out $signsOut"
                    val device = start()
                    assertEquals(row, open, device.looks)
                    device.expire(loginGone)
                    if (signsOut) {
                        device.account.signOut()
                        device.settle()
                        assertEquals(row, emptySet<String>(), device.secrets.files.keys)
                    }
                    device.signInWhole()
                    device.read(hub)
                    assertEquals(row, if (signsOut) locked else open, device.looks)
                }
            }
        }
    }

    /** The Hub ended the sign-in, whose file was deleted then or, without [loginGone], could not be. */
    private fun AccountDevice.expire(loginGone: Boolean) {
        if (loginGone) secrets.files.remove(HubVault.LOGIN)
        port.overviews += Asked.Failed(Unread.Expired)
        read()
        assertTrue(state is HubState.Expired)
        assertEquals(!loginGone, HubVault.LOGIN in secrets.files)
        assertTrue(HubVault.SLOT_KEY in secrets.files)
    }

    @Test
    fun theKeyOfAnotherAccountIsDropped() {
        val device = device(keys)
        device.port.overviews += Asked.Failed(Unread.Expired)
        device.read()
        device.door.approves = ACCOUNT_B
        device.signInWhole()
        assertTrue(device.envelope.keys.all { it.closed })
        device.read(hub.copy(accountId = ACCOUNT_B))
        assertEquals(locked, device.looks)
    }

    @Test
    fun aPassphraseCannotBeTriedWithoutLockedSlots() {
        val device = AccountDevice().also { devices += it }.open()
        for (page in listOf("signed out", "not read")) {
            val typed = "first".toCharArray()
            device.account.unlock(typed)
            assertTrue(page, typed.all { it == '\u0000' })
            device.settle()
            assertEquals(page, 0, device.envelope.unlocks)
            if (page == "signed out") device.signInWhole()
        }
    }

    @Test
    fun aPassphraseInTheLineDoesNotOutliveTheClosedSecrets() {
        val device = device()
        device.port.overviews += Asked.Failed(Unread.Store)
        device.account.read()
        device.unlock("first")
        assertTrue(device.state is HubState.SecretsClosed)
        assertEquals(0, device.envelope.unlocks)
        device.port.answer(hub)
        device.account.retry()
        device.settle()
        assertEquals(UnlockStage.None, device.signedIn.unlock)
        device.unlock("first")
        assertEquals(open, device.looks)
    }
}
