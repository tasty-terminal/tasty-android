package dev.tasty.android.hub

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The end of a sign-in with the native client, against a [FakeHub]. */
@RunWith(AndroidJUnit4::class)
class HubSignOutFfiTest {
    private val hub = FakeHub()
    private val devices = ArrayList<SignInDevice>()

    @After
    fun close() {
        devices.forEach { it.close() }
        hub.close()
    }

    private fun device(
        record: HubRecordState = HubRecordState.New,
        stored: String? = null,
    ): SignInDevice {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        return SignInDevice(hub, app, record, stored).also { devices += it }
    }

    /** A device that signed in and stored a data key. */
    private fun signedIn(): SignInDevice {
        val device = device()
        device.callback(device.approved())
        device.waitUntil("signed in") { device.account.state.value is HubState.SignedIn }
        assertTrue(device.vault.saveSlotKey(device.seat().vaultSeat, ByteArray(32) { 1 }, ByteArray(32) { 2 }))
        return device
    }

    private fun SignInDevice.seat() = (account.state.value as HubState.SignedIn).seat

    /** What the page says once the sign-in has ended. */
    private fun SignInDevice.after(): Set<SignOutNotice> {
        waitUntil("signed out") { account.state.value is HubState.SignedOut }
        return (account.state.value as HubState.SignedOut).after
    }

    private fun revokedToken() = hub.requests(Route.Revoke).single().form()["token"]

    @Test
    fun aSignOutRevokesTheToken() {
        val device = signedIn()
        device.onMain { device.account.signOut() }
        assertEquals(emptySet<SignOutNotice>(), device.after())
        assertEquals(listOf(Route.Token, Route.Revoke), hub.routes())
        assertEquals("refresh-1", revokedToken())
        assertTrue(hub.change { revoked })
        assertEquals(emptySet<String>(), device.secrets.files.keys)
    }

    @Test
    fun aRefreshThatEndsDuringASignOutStoresNothingAndItsTokenIsRevoked() {
        val device = signedIn()
        val held = Held()
        hub.change { expireAccess() }
        hub.next(Route.Token, Fault(held = held))
        device.seat().submit(Errand()) { ask { overview() } }
        held.await()
        device.onMain { device.account.signOut() }
        device.waitUntil("the files are gone") { synchronized(device.vault.lock) { device.secrets.files.isEmpty() } }
        held.release()
        assertEquals(emptySet<SignOutNotice>(), device.after())
        assertEquals("refresh-2", revokedToken())
        assertTrue(hub.change { revoked })
        assertEquals(emptySet<String>(), device.secrets.files.keys)
    }

    @Test
    fun aHubThatDoesNotRevokeIsSaid() {
        val device = signedIn()
        hub.next(Route.Revoke, Fault.answer(HubReply.broken()))
        device.onMain { device.account.signOut() }
        assertEquals(setOf(SignOutNotice.Left), device.after())
        assertEquals(emptySet<String>(), device.secrets.files.keys)
        assertEquals(1, hub.requests(Route.Revoke).size)
    }

    @Test
    fun forgettingADamagedRecordRevokesTheStoredToken() {
        val device = device(HubRecordState.Bad, stored = "refresh-0")
        assertTrue(device.account.state.value is HubState.RecordClosed)
        device.onMain { device.account.forgetDevice() }
        assertEquals(setOf(SignOutNotice.Forgot), device.after())
        assertEquals(listOf(Route.Revoke), hub.routes())
        assertEquals("refresh-0", revokedToken())
        assertEquals(emptySet<String>(), device.secrets.files.keys)
        assertEquals(HubRecordState.New, device.record)
    }
}
