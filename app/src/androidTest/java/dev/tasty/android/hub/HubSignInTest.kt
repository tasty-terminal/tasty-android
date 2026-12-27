package dev.tasty.android.hub

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_account.HubClient

/**
 * A device that uses [hub], with a browser that only writes down what it opens. It has no sign-in,
 * unless [stored] is the refresh token of one. It is ready once its [record] was read.
 */
internal class SignInDevice(
    val hub: FakeHub,
    app: Context,
    @Volatile var record: HubRecordState = HubRecordState.New,
    stored: String? = null,
) : AutoCloseable {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val client: HubClient
    val secrets = FakeSecrets()
    val vault = HubVault(secrets)
    val opened = ArrayList<String>()
    val account: HubAccount

    /** What the device remembers of its accounts. */
    @Volatile var remembered = HubRecord()

    init {
        check(HubTls.init(app)) { "the Hub client is not ready" }
        client = HubClient(hub.address)
        if (stored != null) secrets.files[HubVault.LOGIN] = HubSecretLayout.login(ACCOUNT, stored.toByteArray())
        val kit =
            HubKit(
                HubFfiDoor(client, vault),
                vault,
                { record },
                { remembered },
                ::updateRecord,
                ::deleteRecord,
                FfiEnvelope(),
            ) { "test phone" }
        account = HubAccount({ kit }, { opened.add(it) })
        onMain { account.open() }
        waitUntil("the device is ready") { account.state.value != HubState.Opening }
    }

    private fun updateRecord(change: (HubRecord) -> HubRecord): Boolean {
        remembered = change(remembered)
        return true
    }

    private fun deleteRecord(): Boolean {
        record = HubRecordState.New
        return true
    }

    fun <T> onMain(block: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(block) }
        return checkNotNull(value).getOrThrow()
    }

    /** Begins to sign in from the window [taskId], and has the user approve it; gives the address that comes back. */
    fun approved(taskId: Int = 1): String {
        onMain { account.signIn(taskId) }
        val state = opened.last().substringAfter("state=").substringBefore('&')
        return "$RETURN?code=${hub.approve()}&state=$state"
    }

    fun callback(text: String): CallbackAnswer = onMain { account.callback(text, alone = false) }

    fun waitUntil(
        what: String,
        holds: () -> Boolean,
    ) {
        val end = System.nanoTime() + WAIT_NANOS
        while (!holds()) {
            check(System.nanoTime() < end) { "not so in time: $what" }
            Thread.sleep(50)
        }
    }

    override fun close() = client.close()

    companion object {
        const val RETURN = "io.github.tasty-terminal.tasty:/hub-auth"
        private const val WAIT_NANOS = 20_000_000_000L
    }
}

/** A sign-in with the native client, against a [FakeHub]. */
@RunWith(AndroidJUnit4::class)
class HubSignInTest {
    private val hub = FakeHub()
    private val device = SignInDevice(hub, InstrumentationRegistry.getInstrumentation().targetContext)

    @After
    fun close() {
        device.close()
        hub.close()
    }

    private fun waitForEnd(): HubState {
        device.waitUntil("the sign-in ended") { device.account.state.value !is HubState.SigningIn }
        return device.account.state.value
    }

    private fun notice() = (waitForEnd() as HubState.SignedOut).notice

    @Test
    fun anApprovedSignInIsExchangedOnceAndStored() {
        val address = device.approved()
        assertTrue(device.callback(address).toFront)
        assertTrue(device.callback(address).toFront || device.account.state.value is HubState.SignedIn)
        val seat = (waitForEnd() as HubState.SignedIn).seat
        assertEquals(ACCOUNT, seat.accountId)
        assertEquals("refresh-1", device.secrets.refreshToken())
        assertEquals(listOf(Route.Token), hub.routes())
        assertEquals("test phone", hub.requests().single().form()["device_name"])
    }

    @Test
    fun anAddressWithAnotherStateIsNotExchanged() {
        val address = device.approved()
        for (other in listOf("${address}x", "${SignInDevice.RETURN}?code=1&state=1", SignInDevice.RETURN, "")) {
            assertEquals(CallbackAnswer(toFront = false, taskId = 1), device.callback(other))
        }
        assertEquals(LoginStage.Waiting, (device.account.state.value as HubState.SigningIn).stage)
        assertEquals(emptyList<Route>(), hub.routes())
        // The control.
        device.callback(address)
        assertTrue(waitForEnd() is HubState.SignedIn)
    }

    @Test
    fun aUserWhoDeclinesIsToldSo() {
        for ((error, notice) in mapOf("access_denied" to LoginNotice.Cancelled, "other" to LoginNotice.Unfinished)) {
            val address = device.approved().replace(Regex("code=[^&]*"), "error=$error")
            assertTrue(device.callback(address).toFront)
            assertEquals(notice, notice())
        }
        assertEquals(emptyList<Route>(), hub.routes())
    }

    @Test
    fun anExchangeThatFailsSaysWhy() {
        val faults =
            listOf(
                Fault.answer(HubReply.oauth("invalid_grant")) to LoginNotice.Failed,
                Fault.answer(HubReply.oauth("invalid_request")) to LoginNotice.Unfinished,
                Fault.answer(HubReply.busy()) to LoginNotice.Unfinished,
                Fault.answer(HubReply.broken()) to LoginNotice.Unfinished,
                Fault.answer(HubReply.nonsense()) to LoginNotice.Unfinished,
                Fault.cutAfter() to LoginNotice.Unfinished,
            )
        for ((index, row) in faults.withIndex()) {
            hub.forgetRequests()
            hub.next(Route.Token, row.first)
            device.callback(device.approved())
            assertEquals("$index", row.second, notice())
            assertEquals("$index", listOf(Route.Token), hub.routes())
        }
        val address = device.approved()
        hub.close()
        device.callback(address)
        assertEquals(LoginNotice.Offline, notice())
        assertNull(device.secrets.refreshToken())
    }

    @Test
    fun aSignInThatCannotBeKeptIsRevoked() {
        device.secrets.writesFail = true
        device.callback(device.approved())
        assertEquals(LoginNotice.NotKept, notice())
        device.waitUntil("the Hub was told") { hub.requests(Route.Revoke).isNotEmpty() }
        assertEquals(listOf(Route.Token, Route.Revoke), hub.routes())
        assertTrue(hub.change { revoked })
        assertNull(device.secrets.refreshToken())
    }

    @Test
    fun aNameTheClientRefusesDoesNotStopTheSignIn() {
        HubClient(hub.address).use { client ->
            val door = HubFfiDoor(client, device.vault)
            checkNotNull(door.startLogin()).use { login ->
                val state = login.url.substringAfter("state=").substringBefore('&')
                val check = login.check("${SignInDevice.RETURN}?code=${hub.approve()}&state=$state")
                (check as CallbackCheck.Approved).grant.use { grant ->
                    val exchanged = door.exchange(grant, " a name ")
                    (exchanged as Exchanged.Got).tokens.close()
                }
                assertTrue(login.ended())
            }
        }
        assertNull(hub.requests(Route.Token).single().form()["device_name"])
    }
}
