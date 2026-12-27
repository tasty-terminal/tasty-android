package dev.tasty.android.hub

import dev.tasty.android.net.KeyVaultException.Kind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** How a sign-in is ended on this device and at the Hub, and how a damaged record is deleted. */
class HubSignOutTest {
    private val devices = ArrayList<AccountDevice>()

    @After
    fun end() = devices.forEach { it.end() }

    private fun device(
        secrets: Secrets = Secrets(),
        first: (AccountDevice) -> HubState = { HubState.Opening },
    ) = AccountDevice(secrets, first).also { devices += it }

    /** The files of a device that is signed in as [ACCOUNT_A]. */
    private fun stored(): Secrets {
        val secrets = Secrets()
        secrets.files[HubVault.LOGIN] = HubSecretLayout.login(ACCOUNT_A, "old-token".toByteArray())
        secrets.files[HubVault.SLOT_KEY] = HubSecretLayout.slotKey(ACCOUNT_A, FINGERPRINT, DATA_KEY)
        return secrets
    }

    private fun signedIn() = device(stored()).open()

    /** A device whose record is damaged. */
    private fun damaged(secrets: Secrets = stored()): AccountDevice {
        val device = device(secrets)
        device.record = HubRecordState.Bad
        device.open()
        device.assertDamaged()
        return device
    }

    private fun AccountDevice.assertDamaged() = assertEquals(HubRecordState.Bad, (state as HubState.RecordClosed).why)

    private fun AccountDevice.after() = (state as HubState.SignedOut).after

    private fun AccountDevice.seat() = (state as HubState.Seated).seat

    private fun AccountDevice.signOut() {
        account.signOut()
        settle()
    }

    private fun AccountDevice.forget() {
        account.forgetDevice()
        settle()
    }

    // Signing out

    @Test
    fun aSignOutDeletesTheFilesAndThenAsksTheHub() {
        val device = signedIn()
        val seat = device.seat()
        device.door.duringSignOut = { assertEquals(emptySet<String>(), device.secrets.files.keys) }
        device.account.signOut()
        assertFalse((device.state as HubState.SigningOut).failed)
        // Neither a second tap nor going back does anything while it runs.
        device.account.signOut()
        device.account.cancelSignOut()
        assertTrue(device.state is HubState.SigningOut)
        device.settle()
        assertEquals(listOf("delete slot-key", "delete login"), device.secrets.changes)
        assertEquals(1, device.door.signOuts)
        assertEquals(1, device.door.closedSessions)
        assertTrue(seat.closed)
        assertEquals(emptySet<SignOutNotice>(), device.after())
        assertEquals(SignOut.NotOwner, device.vault.signOut(seat.vaultSeat))
        // There is nothing to sign out of any more.
        device.signOut()
        assertEquals(1, device.door.signOuts)
    }

    @Test
    fun aFileThatCannotBeDeletedStopsTheSignOut() {
        val left =
            mapOf(
                HubVault.SLOT_KEY to setOf(HubVault.LOGIN, HubVault.SLOT_KEY),
                HubVault.LOGIN to setOf(HubVault.LOGIN),
            )
        for ((stays, files) in left) {
            val device = signedIn()
            val before = device.state
            val seat = device.seat()
            device.secrets.deleteFails += stays
            device.signOut()
            assertTrue(stays, (device.state as HubState.SigningOut).failed)
            assertEquals(files, device.secrets.files.keys)
            assertEquals(stays, 0, device.door.signOuts)
            assertEquals(stays, 0, device.door.closedSessions)
            // The seat stays, so it still stores a key.
            assertEquals(stays, "stored", seat.putKey(seat.keyNumber()) { "stored" })
            assertFalse(stays, seat.keyDroppedSince(seat.keyNumberNow()))
            device.account.cancelSignOut()
            assertSame(before, device.state)
            assertFalse(stays, device.seat().closed)

            device.signOut()
            assertTrue(stays, (device.state as HubState.SigningOut).failed)
            // The control: it goes on to the end once the file can be deleted.
            device.secrets.deleteFails.clear()
            device.signOut()
            assertEquals(emptySet<SignOutNotice>(), device.after())
            assertEquals(emptySet<String>(), device.secrets.files.keys)
            assertEquals(stays, 1, device.door.signOuts)
            assertEquals(stays, 1, device.door.closedSessions)
            assertNull(stays, seat.putKey(seat.keyNumber()) { "stored" })
        }
    }

    @Test
    fun aDataKeyThatWasBegunBeforeASignOutIsNotStored() {
        val device = signedIn()
        val seat = device.seat()
        val number = seat.keyNumber()
        // The control.
        assertEquals("stored", seat.putKey(number) { "stored" })
        device.signOut()
        assertNull(seat.putKey(number) { "stored" })
        // Nor one that is begun after it.
        assertNull(seat.putKey(seat.keyNumber()) { "stored" })
        assertTrue(seat.keyDroppedSince(seat.keyNumberNow()))
    }

    @Test
    fun aSignOutAfterTheSignInExpiredAsksNothing() {
        for (atStart in listOf(false, true)) {
            for (loginGone in listOf(false, true)) {
                val name = "atStart=$atStart loginGone=$loginGone"
                val device = device { it.expired(atStart = atStart, loginGone = loginGone) }
                val seat = device.seat()
                val files = if (loginGone) setOf(HubVault.SLOT_KEY) else setOf(HubVault.LOGIN, HubVault.SLOT_KEY)
                assertEquals(name, files, device.secrets.files.keys)
                device.signOut()
                assertEquals(name, emptySet<String>(), device.secrets.files.keys)
                assertEquals(name, 0, device.door.signOuts)
                assertEquals(name, emptySet<SignOutNotice>(), device.after())
                assertTrue(name, seat.closed)
            }
        }
    }

    @Test
    fun aSeatThatWasTakenOverDeletesNothing() {
        for (atStart in listOf(false, true)) {
            val device = device { it.expired(atStart = atStart) }
            val old = device.seat().vaultSeat
            device.signIn()
            device.callback()
            device.settle()
            device.secrets.changes.clear()
            assertTrue(device.vault.clearLogin(old))
            assertEquals(SignOut.NotOwner, device.vault.signOut(old))
            assertEquals(emptyList<String>(), device.secrets.changes)
            // The control: the new one deletes both.
            device.signOut()
            assertEquals(listOf("delete slot-key", "delete login"), device.secrets.changes)
            assertEquals(1, device.door.signOuts)
        }
    }

    @Test
    fun aHubThatDoesNotConfirmIsSaid() {
        val device = signedIn()
        device.door.tellsHub = false
        device.signOut()
        assertEquals(setOf(SignOutNotice.Left), device.after())
        assertEquals(1, device.door.closedSessions)
    }

    @Test
    fun aHubThatAnswersTooLateIsNotWaitedFor() {
        val device = signedIn()
        device.account.signOut()
        device.line.run()
        // Deletes the files.
        device.io.runOne()
        while (device.main.waiting + device.line.waiting > 0) {
            device.main.run()
            device.line.run()
        }
        assertTrue(device.state is HubState.SigningOut)
        assertEquals(1, device.io.waiting)
        device.signOutWait.complete(Unit)
        device.main.run()
        val page = device.state
        assertEquals(setOf(SignOutNotice.Left), device.after())
        assertEquals(0, device.door.signOuts)
        // The request goes on to its end, and nobody hears the answer.
        device.settle()
        assertEquals(1, device.door.signOuts)
        assertEquals(1, device.door.closedSessions)
        assertSame(page, device.state)
    }

    // Deleting a damaged record

    @Test
    fun forgettingDeletesTheRecordLast() {
        val device = damaged()
        device.door.duringSignOut = { assertEquals(HubRecordState.New, device.record) }
        device.account.forgetDevice()
        assertEquals(HubState.Opening, device.state)
        // A second tap does nothing.
        device.account.forgetDevice()
        device.settle()
        assertEquals(listOf("delete slot-key", "delete login", "delete record"), device.secrets.changes)
        assertEquals(1, device.door.restored)
        assertEquals(1, device.door.signOuts)
        assertEquals(1, device.door.closedSessions)
        assertEquals(setOf(SignOutNotice.Forgot), device.after())
        assertTrue(device.secrets.handed.isNotEmpty())
        assertTrue(device.secrets.handed.all { bytes -> bytes.all { it == 0.toByte() } })
        // The device can sign in again.
        device.signIn()
        device.callback()
        device.settle()
        assertTrue(device.state is HubState.SignedIn)
    }

    @Test
    fun forgettingThatCannotDeleteAFileCanBeDoneAgain() {
        for (stays in listOf(HubVault.SLOT_KEY, HubVault.LOGIN)) {
            val device = damaged()
            device.secrets.deleteFails += stays
            repeat(2) {
                device.forget()
                device.assertDamaged()
                assertFalse(stays, "delete record" in device.secrets.changes)
                assertEquals(stays, 0, device.door.signOuts)
            }
            device.secrets.deleteFails.clear()
            device.forget()
            assertEquals(setOf(SignOutNotice.Forgot), device.after())
            assertEquals(stays, 1, device.door.signOuts)
        }
    }

    @Test
    fun aRecordThatCannotBeDeletedStillEndsTheSignIn() {
        val device = damaged()
        device.recordStays = true
        device.forget()
        device.assertDamaged()
        assertEquals(emptySet<String>(), device.secrets.files.keys)
        assertEquals(1, device.door.signOuts)
        assertEquals(1, device.door.closedSessions)
        // Again, and also after the record was read again.
        device.forget()
        device.assertDamaged()
        device.account.retry()
        device.settle()
        device.assertDamaged()
        device.recordStays = false
        device.forget()
        assertEquals(setOf(SignOutNotice.Forgot), device.after())
        assertEquals(1, device.door.signOuts)
    }

    @Test
    fun forgettingWithoutASignInThatCanBeReadAsksNothing() {
        val rows =
            mapOf<String, (Secrets) -> Unit>(
                "nothing" to { it.files.clear() },
                "only the data key" to { it.files.remove(HubVault.LOGIN) },
                "the Keystore does not open" to { it.loadFails[HubVault.LOGIN] = failure(Kind.Keystore) },
                "the file does not open" to { it.loadFails[HubVault.LOGIN] = failure(Kind.Storage) },
                "the Keystore key is gone" to { it.loadFails[HubVault.LOGIN] = failure(Kind.KeyMissing) },
            )
        for ((name, change) in rows) {
            val device = damaged(stored().also(change))
            device.forget()
            assertEquals(name, setOf(SignOutNotice.Forgot), device.after())
            assertEquals(name, emptySet<String>(), device.secrets.files.keys)
            assertEquals(name, 0, device.door.restored)
            assertEquals(name, 0, device.door.signOuts)
        }
    }

    @Test
    fun aStoredTokenTheClientRefusesIsForgottenToo() {
        val device = damaged()
        device.door.refusesStored = true
        device.forget()
        assertEquals(setOf(SignOutNotice.Forgot), device.after())
        assertEquals(0, device.door.signOuts)
    }

    @Test
    fun onlyADamagedRecordIsDeleted() {
        for (why in listOf(HubRecordState.Unreadable, HubRecordState.Newer)) {
            val device = device(stored())
            device.record = why
            device.open()
            val page = device.state
            device.forget()
            assertSame("$why", page, device.state)
            assertEquals("$why", emptyList<String>(), device.secrets.changes)
            assertEquals("$why", 0, device.secrets.handed.size)
        }
        val device = signedIn()
        device.forget()
        assertTrue(device.state is HubState.SignedIn)
    }

    @Test
    fun aHubThatDoesNotConfirmWhileForgettingIsSaid() {
        val device = damaged()
        device.door.tellsHub = false
        device.forget()
        assertEquals(setOf(SignOutNotice.Forgot, SignOutNotice.Left), device.after())
    }

    // What is left to say

    @Test
    fun whatASignOutLeftToSayIsClosedOneByOne() {
        val device = damaged()
        device.door.tellsHub = false
        device.forget()
        // It stays when a sign-in begins and ends without one.
        device.signIn()
        device.callback(FakeDoor.DECLINED)
        val page = device.state as HubState.SignedOut
        assertEquals(LoginNotice.Cancelled, page.notice)
        assertEquals(setOf(SignOutNotice.Forgot, SignOutNotice.Left), page.after)
        device.account.closeNotice(SignOutNotice.Forgot)
        assertEquals(setOf(SignOutNotice.Left), device.after())
        assertEquals(LoginNotice.Cancelled, (device.state as HubState.SignedOut).notice)
        device.account.closeNotice()
        assertEquals(setOf(SignOutNotice.Left), device.after())
        device.account.closeNotice(SignOutNotice.Left)
        assertEquals(emptySet<SignOutNotice>(), device.after())
    }
}
