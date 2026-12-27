package dev.tasty.android.hub

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_account.HubClient
import uniffi.tasty_account.HubSession
import uniffi.tasty_account.LoginCallback
import uniffi.tasty_account.SlotSave
import uniffi.tasty_account.TokenSet
import java.security.KeyStore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The reads of the native client and its tokens, against a [FakeHub]. */
@RunWith(AndroidJUnit4::class)
class HubFfiTest {
    private val app: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val hub = FakeHub()
    private val device = FakeDevice(hub, app)
    private val port = device.port

    @After
    fun close() {
        device.close()
        hub.close()
    }

    private fun failed(why: Unread) = Asked.Failed(why)

    @Test
    fun theAccountIsReadAsTheHubSentIt() {
        val slots = listOf(SlotMark(4, false, 1), SlotMark(5, false, 2), SlotMark(2, true, 0))
        val account = AccountSeen(ACCOUNT, 10, 1, KeyStateSeen(PLAIN_KEY_STATE), slots)
        assertEquals(Asked.Got(account), port.overview())
        assertEquals(listOf(Route.Token, Route.Overview), hub.routes())

        hub.change { startEmpty() }
        val empty = AccountSeen(ACCOUNT, 0, 0, null, List(SLOT_COUNT) { SlotMark(0, true, 0) })
        assertEquals(Asked.Got(empty), port.overview())
    }

    @Test
    fun aSlotIsReadAsTheHubSentIt() {
        fun read(slot: Int) = (port.readSlot(slot) as Asked.Got).value
        val full = read(2)
        assertEquals(SlotSeen(2, 5, 1, empty = false), full.seen)
        assertArrayEquals(byteArrayOf(2, 2), full.payload)
        val empty = read(3)
        assertEquals(SlotSeen(3, 2, 1, empty = true), empty.seen)
        assertNull(empty.payload)
        hub.change { startEmpty() }
        assertEquals(SlotSeen(2, 0, 0, empty = true), read(2).seen)
    }

    @Test
    fun aReadThatFailsSaysWhy() {
        device.ready()
        val faults =
            listOf(
                Fault.answer(HubReply.busy()) to Unread.Busy,
                Fault.answer(HubReply(429, "")) to Unread.Busy,
                Fault.answer(HubReply.problem(503, "down", retryAfter = 5)) to Unread.Busy,
                Fault.answer(HubReply.broken()) to Unread.Unreadable,
                Fault.answer(HubReply.nonsense()) to Unread.Unreadable,
                Fault.answer(HubReply.problem(403, "forbidden")) to Unread.Unreadable,
                Fault.cutBefore() to Unread.Offline,
                Fault.cutAfter() to Unread.Offline,
            )
        for ((index, row) in faults.withIndex()) {
            val (fault, why) = row
            hub.forgetRequests()
            hub.next(Route.Overview, fault)
            hub.next(Route.ReadSlot, fault)
            assertEquals("$index", failed(why), port.overview())
            assertEquals("$index", failed(why), port.readSlot(1))
            assertEquals("$index", listOf(Route.Overview, Route.ReadSlot), hub.routes())
        }
        // The control: nothing of it stayed.
        assertTrue(port.overview() is Asked.Got)
        hub.close()
        assertEquals(failed(Unread.Offline), port.overview())
    }

    @Test
    fun aHubThatIsNotThereIsOfflineForTheRefreshToo() {
        hub.close()
        assertEquals(failed(Unread.Offline), port.overview())
        assertEquals("refresh-0", device.secrets.refreshToken())
    }

    @Test
    fun anExpiredAccessTokenIsRefreshedOnce() {
        device.ready()
        assertEquals("refresh-1", device.secrets.refreshToken())
        hub.change { expireAccess() }
        assertTrue(port.overview() is Asked.Got)
        assertEquals(listOf(Route.Overview, Route.Token, Route.Overview), hub.routes())
        assertEquals("refresh-2", device.secrets.refreshToken())
        assertEquals("refresh-2", hub.change { refresh })
    }

    @Test
    fun aRefreshWhoseAnswerIsLostIsSentAgainAtOnce() {
        hub.next(Route.Token, Fault.cutAfter(), Fault.cutBefore())
        assertTrue(port.overview() is Asked.Got)
        // Two of the client for the first read, and one for the read that was called again.
        assertEquals(List(3) { Route.Token } + Route.Overview, hub.routes())
        assertEquals("refresh-1", device.secrets.refreshToken())
    }

    @Test
    fun aRefreshThatStaysLostIsGivenUp() {
        hub.next(Route.Token, Fault.cutAfter(), Fault.cutAfter(), Fault.cutAfter(), Fault.cutAfter())
        assertEquals(failed(Unread.Offline), port.readSlot(1))
        assertEquals(List(4) { Route.Token }, hub.routes())
        assertEquals("refresh-0", device.secrets.refreshToken())
    }

    @Test
    fun aHubThatAsksToWaitIsNotAskedAgain() {
        hub.next(Route.Token, Fault.cutAfter(), Fault.answer(HubReply.busy()))
        assertEquals(failed(Unread.Busy), port.overview())
        assertEquals(List(2) { Route.Token }, hub.routes())
    }

    @Test
    fun aWriteIsNotCalledAgainForALostRefresh() {
        hub.next(Route.Token, Fault.cutAfter(), Fault.cutAfter())
        SlotSave(ACCOUNT, 1u, 4u, 1u, byteArrayOf(9)).use { save ->
            val failure = WriteFailure(null, Unread.Offline)
            assertEquals(SaveAnswer.Failed(failure), port.saveSlot(FfiSave(1, save)))
        }
        assertEquals(List(2) { Route.Token }, hub.routes())
    }

    @Test
    fun anExpiredSignInIsDeletedAndTheDataKeyStays() {
        assertTrue(device.vault.saveSlotKey(device.seat, ByteArray(32), ByteArray(32)))
        device.ready()
        hub.change { revokeAll() }
        assertEquals(failed(Unread.Expired), port.overview())
        assertEquals(listOf(Route.Overview, Route.Token), hub.routes())
        assertEquals(setOf(HubVault.SLOT_KEY), device.secrets.files.keys)
        hub.forgetRequests()
        assertEquals(failed(Unread.Expired), port.readSlot(1))
        assertEquals(emptyList<Route>(), hub.routes())
    }

    @Test
    fun aSignInThatCannotBeDeletedIsExpiredToo() {
        hub.change { revokeAll() }
        device.secrets.deletesFail = true
        assertEquals(failed(Unread.Expired), port.overview())
        assertEquals("refresh-0", device.secrets.refreshToken())
    }

    @Test
    fun aTokenThatWasNotStoredIsStoredWithTheNextRequest() {
        device.secrets.writesFail = true
        assertEquals(failed(Unread.Store), port.overview())
        assertEquals(LoginStore.Locked, device.store.lastFailure)
        assertEquals("refresh-0", device.secrets.refreshToken())
        device.secrets.writesFail = false
        assertTrue(port.overview() is Asked.Got)
        assertNull(device.store.lastFailure)
        assertEquals("refresh-1", device.secrets.refreshToken())
        assertEquals(listOf(Route.Token, Route.Overview), hub.routes())
    }

    @Test
    fun aClosedStoreTouchesNothing() {
        device.store.close()
        assertEquals(failed(Unread.Store), port.overview())
        assertEquals(LoginStore.Refused, device.store.lastFailure)
        assertEquals("refresh-0", device.secrets.refreshToken())
        device.store.clear()
        assertEquals("refresh-0", device.secrets.refreshToken())
    }

    /** Signs in as the browser would, up to the tokens. */
    private fun signIn(client: HubClient): TokenSet =
        client.startLogin().use { login ->
            val state = login.authorizeUrl().substringAfter("state=").substringBefore('&')
            val code = hub.approve()
            val callback = login.checkCallback("io.github.tasty-terminal.tasty:/hub-auth?code=$code&state=$state")
            (callback as LoginCallback.Approved).grant.use { client.exchangeCode(it, null) }
        }

    @Test
    fun aNewSignInIsStoredBeforeItsFirstRequest() {
        val secrets = FakeSecrets()
        val vault = HubVault(secrets)
        HubClient(hub.address).use { client ->
            signIn(client).use { tokens ->
                assertNull(secrets.refreshToken())
                HubSession.start(client, tokens, HubTokenStore(vault, vault.newSeat())).use { session ->
                    assertEquals("refresh-1", secrets.refreshToken())
                    assertEquals(listOf(Route.Token), hub.routes())
                    assertTrue(HubFfi(session).overview() is Asked.Got)
                    client.revoke(tokens)
                    assertEquals(listOf(Route.Token, Route.Overview, Route.Revoke), hub.routes())
                    assertEquals(failed(Unread.Expired), HubFfi(session).overview())
                }
            }
        }
    }

    @Test
    fun theRealStoreKeepsTheNewToken() {
        HubClient(hub.address).use { client ->
            val address = client.address()
            check(!HubVault.folder(app, address).exists())
            try {
                val vault = HubVault.forHub(app, address)
                val seat = vault.newSeat()
                val token = hub.change { refresh }.toByteArray()
                assertEquals(LoginStore.Stored, vault.saveLogin(seat, ACCOUNT, token))
                HubSession.restore(client, ACCOUNT, token, HubTokenStore(vault, seat)).use { session ->
                    assertTrue(HubFfi(session).overview() is Asked.Got)
                }
                // What a new process reads.
                val login = HubVault.forHub(app, address).run { readLogin(newSeat()) }
                assertTrue("$login", login is VaultRead.Found)
                (login as VaultRead.Found<StoredLogin>).value.use {
                    assertEquals(ACCOUNT, it.accountId)
                    assertEquals("refresh-1", String(it.refreshToken))
                }
            } finally {
                HubVault.folder(app, address).deleteRecursively()
                KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(HubVault.alias(address))
            }
        }
    }

    @Test
    fun theFakeHubHoldsAnAnswerBack() {
        device.ready()
        val held = Held()
        hub.next(Route.Overview, Fault(held = held))
        val answer = CompletableFuture<Asked<AccountSeen>>()
        thread(name = "reader") { answer.complete(port.overview()) }
        held.await()
        assertFalse(answer.isDone)
        held.release()
        assertTrue(answer.get(20, TimeUnit.SECONDS) is Asked.Got)
    }

    @Test
    fun theFakeHubCarriesOutALostRequestLater() {
        device.ready()
        hub.next(Route.ClearSlot, Fault.cutBefore(), Fault.cutBefore())
        assertEquals(ClearAnswer.Failed(WriteFailure(Unconfirmed.Lost, Unread.Offline)), port.clearSlot(1, 4))
        assertEquals(4L, hub.change { slots[0].generation })
        val lost = hub.requests(Route.ClearSlot).last()
        assertEquals(200, hub.applyLater(lost).status)
        assertEquals(5L, hub.change { slots[0].generation })
        assertNull(hub.change { slots[0].payload })
        // The other sending of it finds the slot changed.
        assertEquals(412, hub.applyLater(lost).status)
    }

    @Test
    fun theFakeHubShowsNoTokenAndNoContent() {
        SlotSave(ACCOUNT, 1u, 4u, 1u, "conspicuous".toByteArray()).use { port.saveSlot(FfiSave(1, it)) }
        val text = hub.requests().toString()
        assertTrue(text, "PUT /api/v1/me/settings/slots/1 (" in text)
        for (hidden in listOf("refresh-", "access-", "payload", "request_id")) assertFalse(text, hidden in text)
    }
}
