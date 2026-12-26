package dev.tasty.android.hub

import dev.tasty.android.net.KeyVaultException.Kind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** How the app opens what it has of the Hub, and how a sign-in goes, step by step. */
class HubAccountTest {
    private val devices = ArrayList<AccountDevice>()

    @After
    fun end() = devices.forEach { it.end() }

    private fun device(
        secrets: Secrets = Secrets(),
        first: (AccountDevice) -> HubState = { HubState.Opening },
    ) = AccountDevice(secrets, first).also { devices += it }

    private fun signedOut() = device().open()

    /** What a device has that is signed in as [ACCOUNT_A]. */
    private fun stored(): Secrets {
        val secrets = Secrets()
        val vault = HubVault(secrets) {}
        val seat = vault.newSeat()
        assertEquals(LoginStore.Stored, vault.saveLogin(seat, ACCOUNT_A, "old-token".toByteArray()))
        assertTrue(vault.saveSlotKey(seat, FINGERPRINT, DATA_KEY))
        secrets.changes.clear()
        secrets.handed.clear()
        return secrets
    }

    private fun AccountDevice.stage() = (state as HubState.SigningIn).stage

    private fun AccountDevice.notice() = (state as HubState.SignedOut).notice

    private fun AccountDevice.closed() = state as HubState.SecretsClosed

    private fun answer(toFront: Boolean) = CallbackAnswer(toFront, AccountDevice.WINDOW)

    // Opening

    @Test
    fun aDeviceWithoutASignInIsSignedOut() {
        val device = signedOut()
        assertNull(device.notice())
        // A second call reads nothing.
        device.account.open()
        assertEquals(0, device.io.waiting)
    }

    @Test
    fun aStoredSignInGoesOn() {
        val device = device(stored()).open()
        val seat = (device.state as HubState.SignedIn).seat
        assertEquals(ACCOUNT_A, seat.accountId)
        // It owns the files.
        assertTrue(device.vault.readSlotKey(seat.vaultSeat) is VaultRead.Found)
        assertEquals(0, device.door.exchanges)
        // Nothing else begins from here.
        device.signIn()
        assertTrue(device.state is HubState.SignedIn)
        assertEquals(0, device.door.logins.size)
    }

    @Test
    fun aHubThatCannotBeUsedYetIsTriedAgain() {
        val device = device()
        device.connects = false
        device.open()
        assertEquals(SecretsWhy.Unread, device.closed().why)
        assertNull(device.closed().under)
        device.connects = true
        device.account.retry()
        device.settle()
        assertNull(device.notice())
    }

    @Test
    fun aRecordThatCannotBeUsedKeepsTheSecretsClosed() {
        for (why in listOf(HubRecordState.Unreadable, HubRecordState.Newer, HubRecordState.Bad)) {
            val device = device(stored())
            device.record = why
            device.open()
            assertEquals(why, (device.state as HubState.RecordClosed).why)
            assertEquals(0, device.secrets.handed.size)
            device.signIn()
            assertTrue(device.state is HubState.RecordClosed)
            device.record = HubRecordState.Ready
            device.account.retry()
            device.settle()
            assertTrue("$why", device.state is HubState.SignedIn)
        }
    }

    @Test
    fun aStoredSignInThatCannotBeReadIsReadAgain() {
        for ((kind, why) in mapOf(Kind.Keystore to SecretsWhy.Store, Kind.Storage to SecretsWhy.Unread)) {
            val device = device(stored())
            device.secrets.loadFails[HubVault.LOGIN] = failure(kind)
            device.open()
            repeat(2) {
                assertEquals(why, device.closed().why)
                device.account.retry()
                // A second tap while it reads does nothing.
                device.account.retry()
                assertEquals(HubState.Opening, device.state)
                device.settle()
            }
            device.secrets.loadFails.clear()
            device.account.retry()
            device.settle()
            assertTrue("$kind", device.state is HubState.SignedIn)
            assertEquals(emptyList<String>(), device.secrets.changes)
        }
    }

    @Test
    fun aLostKeystoreKeySignsOut() {
        val device = device(stored())
        device.secrets.loadFails[HubVault.LOGIN] = failure(Kind.KeyMissing)
        device.open()
        assertNull(device.notice())
        assertEquals(emptySet<String>(), device.secrets.files.keys)
    }

    @Test
    fun aStoredTokenTheClientRefusesIsDeleted() {
        val device = device(stored())
        device.door.refusesStored = true
        device.secrets.deleteFails += HubVault.LOGIN
        device.open()
        assertEquals(SecretsWhy.Unread, device.closed().why)
        device.secrets.deleteFails.clear()
        device.account.retry()
        device.settle()
        assertNull(device.notice())
        assertEquals(setOf(HubVault.SLOT_KEY), device.secrets.files.keys)
        // The next sign-in takes the files over.
        device.signIn()
        device.callback()
        device.settle()
        assertTrue(device.state is HubState.SignedIn)
    }

    // Signing in

    @Test
    fun anApprovedSignInIsStored() {
        val device = signedOut()
        device.signIn()
        assertEquals(LoginStage.Waiting, device.stage())
        assertEquals(listOf("https://hub.test/1"), device.opened)
        assertEquals(answer(toFront = true), device.callback())
        assertEquals(LoginStage.Exchanging, device.stage())
        device.door.duringStart = { assertEquals(LoginStage.Storing, device.stage()) }
        device.settle()
        val seat = (device.state as HubState.SignedIn).seat
        assertEquals(ACCOUNT_A, seat.accountId)
        assertEquals("new-token", device.storedToken())
        assertTrue(device.vault.saveSlotKey(seat.vaultSeat, FINGERPRINT, DATA_KEY))
        assertEquals(1, device.door.exchanges)
        assertEquals(listOf<String?>("phone"), device.door.sentNames)
        assertEquals(0, device.door.revokes)
        assertEquals(0, device.door.closedSessions)
        assertTrue(device.door.tokens.all { it.closed })
        assertTrue(device.door.logins.all { it.closed })
    }

    @Test
    fun aNewSignInClosesTheSeatBefore() {
        lateinit var expired: HubState.Expired
        val device = device { it.expired().also { page -> expired = page } }
        device.signIn()
        assertFalse(expired.seat.closed)
        device.callback()
        device.settle()
        assertTrue(expired.seat.closed)
        val seat = (device.state as HubState.SignedIn).seat
        assertFalse(seat.closed)
        // The data key of the same account stays, and the old seat reaches no file.
        assertTrue(device.vault.readSlotKey(seat.vaultSeat) is VaultRead.Found)
        assertEquals(SignOut.NotOwner, device.vault.signOut(expired.seat.vaultSeat))
    }

    @Test
    fun anAddressForAnotherAttemptChangesNothing() {
        val device = signedOut()
        device.signIn()
        assertEquals(answer(toFront = false), device.callback("app:/of-another-state"))
        assertEquals(answer(toFront = false), device.account.callback(null, alone = false))
        device.settle()
        assertEquals(LoginStage.Waiting, device.stage())
        assertEquals(0, device.door.exchanges)
        // The control: the right one still counts.
        device.callback()
        device.settle()
        assertEquals(1, device.door.exchanges)
    }

    @Test
    fun anAddressWithoutAnAttemptChangesNothing() {
        val device = signedOut()
        assertEquals(CallbackAnswer(toFront = false, taskId = null), device.callback())
        assertEquals(CallbackAnswer(toFront = true, taskId = null), device.callback(alone = true))
        device.settle()
        assertNull(device.notice())
        assertEquals(0, device.door.exchanges)
        // Also before anything was read.
        val closed = device()
        assertEquals(CallbackAnswer(toFront = true, taskId = null), closed.callback(alone = true))
        assertEquals(HubState.Opening, closed.state)
    }

    @Test
    fun theRightAddressTwiceIsExchangedOnce() {
        val device = signedOut()
        device.signIn()
        device.callback()
        assertEquals(answer(toFront = true), device.callback())
        device.door.duringStart = { assertEquals(answer(toFront = true), device.callback()) }
        device.settle()
        assertEquals(CallbackAnswer(toFront = false, taskId = null), device.callback())
        device.settle()
        assertEquals(1, device.door.exchanges)
        assertTrue(device.state is HubState.SignedIn)
    }

    @Test
    fun anAddressAfterTheUserGaveUpIsDropped() {
        val device = signedOut()
        device.signIn()
        device.account.cancelSignIn()
        assertNull(device.notice())
        assertEquals(CallbackAnswer(toFront = false, taskId = null), device.callback())
        device.settle()
        assertEquals(0, device.door.exchanges)
        assertTrue(device.door.logins.all { it.closed })
    }

    @Test
    fun whatTheHubRefusesIsSaid() {
        val ends = mapOf(FakeDoor.DECLINED to LoginNotice.Cancelled, FakeDoor.BROKEN to LoginNotice.Unfinished)
        for ((text, notice) in ends) {
            val device = signedOut()
            device.signIn()
            assertEquals(answer(toFront = true), device.callback(text))
            assertEquals(notice, device.notice())
            device.settle()
            assertEquals(0, device.door.exchanges)
        }
    }

    @Test
    fun anExchangeThatFailsIsSaidAndNotSentAgain() {
        val ends =
            mapOf(
                ExchangeFailure.Offline to LoginNotice.Offline,
                ExchangeFailure.InvalidGrant to LoginNotice.Failed,
                ExchangeFailure.Other to LoginNotice.Unfinished,
            )
        for ((why, notice) in ends) {
            val device = signedOut()
            device.door.exchangeFails = why
            device.signIn()
            device.callback()
            device.settle()
            assertEquals(notice, device.notice())
            assertEquals(1, device.door.exchanges)
            assertEquals(0, device.door.revokes)
        }
    }

    @Test
    fun aNoticeStaysUntilItIsClosedOrTheNextSignIn() {
        val device = signedOut()
        device.signIn()
        device.callback(FakeDoor.DECLINED)
        device.account.open()
        device.settle()
        assertEquals(LoginNotice.Cancelled, device.notice())
        device.account.closeNotice()
        assertNull(device.notice())
        device.signIn()
        device.callback(FakeDoor.DECLINED)
        device.signIn()
        device.account.cancelSignIn()
        assertNull(device.notice())
    }

    @Test
    fun theWaitEndsAfterTenMinutes() {
        val device = signedOut()
        device.time = 1000
        device.signIn()
        device.time += LOGIN_LIMIT_MS - 1
        device.account.checkTime()
        assertEquals(LoginStage.Waiting, device.stage())
        device.time += 1
        device.account.checkTime()
        assertEquals(LoginNotice.TimedOut, device.notice())
        // The client's own time can end it too.
        device.signIn()
        device.door.logins
            .last()
            .over = true
        device.account.checkTime()
        assertEquals(LoginNotice.TimedOut, device.notice())
        device.signIn()
        device.door.logins
            .last()
            .over = true
        assertEquals(answer(toFront = true), device.callback())
        assertEquals(LoginNotice.TimedOut, device.notice())
    }

    @Test
    fun anAnswerAfterTenMinutesIsTooLateBeforeAnythingChecksTheTime() {
        for (text in listOf(FakeDoor.APPROVED, FakeDoor.DECLINED, FakeDoor.BROKEN)) {
            val device = signedOut()
            device.time = 1000
            device.signIn()
            device.time += LOGIN_LIMIT_MS
            // An address for another attempt still does nothing.
            assertEquals(answer(toFront = false), device.callback("app:/of-another-state"))
            assertEquals(LoginStage.Waiting, device.stage())
            assertFalse(
                device.door.logins
                    .single()
                    .over,
            )
            assertEquals(answer(toFront = true), device.callback(text))
            device.settle()
            assertEquals(text, LoginNotice.TimedOut, device.notice())
            assertEquals(0, device.door.exchanges)
            assertEquals(0, device.door.revokes)
            assertNull(device.storedToken())
            assertEquals(if (text == FakeDoor.APPROVED) 1 else 0, device.door.grants.size)
            assertTrue(device.door.grants.all { it.closed })
        }
    }

    @Test
    fun anApprovalJustBeforeTenMinutesIsExchanged() {
        val device = signedOut()
        device.time = 1000
        device.signIn()
        device.time += LOGIN_LIMIT_MS - 1
        assertEquals(answer(toFront = true), device.callback())
        device.settle()
        assertTrue(device.state is HubState.SignedIn)
        assertEquals(1, device.door.exchanges)
        assertTrue(
            device.door.grants
                .single()
                .closed,
        )
    }

    @Test
    fun theTimeDoesNotCountOnceTheAnswerCame() {
        val device = signedOut()
        device.signIn()
        device.callback()
        device.door.duringExchange = {
            device.time += 2 * LOGIN_LIMIT_MS
            device.account.checkTime()
            assertEquals(LoginStage.Exchanging, device.stage())
        }
        device.settle()
        assertTrue(device.state is HubState.SignedIn)
    }

    @Test
    fun tokensThatComeAfterTheUserGaveUpAreRevoked() {
        val device = signedOut()
        device.door.duringExchange = { device.account.cancelSignIn() }
        device.signIn()
        device.callback()
        device.settle()
        assertNull(device.notice())
        assertEquals(1, device.door.revokes)
        assertNull(device.storedToken())
        // Not even when another attempt waits by then.
        device.door.duringExchange = {
            device.account.cancelSignIn()
            device.signIn()
        }
        device.signIn()
        device.callback()
        device.settle()
        assertEquals(LoginStage.Waiting, device.stage())
        assertEquals(2, device.door.revokes)
        assertNull(device.storedToken())
    }

    @Test
    fun aSignInThatIsBeingStoredIsNotCancelled() {
        val device = signedOut()
        device.door.duringStart = { device.account.cancelSignIn() }
        device.signIn()
        device.callback()
        device.settle()
        assertTrue(device.state is HubState.SignedIn)
        assertEquals(0, device.door.revokes)
    }

    @Test
    fun aDeviceWithoutABrowserSaysSo() {
        val device = signedOut()
        device.hasBrowser = false
        device.signIn()
        assertEquals(LoginNotice.NoBrowser, device.notice())
        assertEquals(CallbackAnswer(toFront = false, taskId = null), device.callback())
        device.hasBrowser = true
        device.signIn()
        device.account.reopenBrowser()
        assertEquals(listOf("https://hub.test/2", "https://hub.test/2"), device.opened)
        device.hasBrowser = false
        device.account.reopenBrowser()
        assertEquals(LoginNotice.NoBrowser, device.notice())
        device.door.cannotStart = true
        device.signIn()
        assertEquals(LoginNotice.Unfinished, device.notice())
    }

    @Test
    fun anotherAccountDoesNotConfirmAChange() {
        for (what in UnsureWhat.entries) {
            lateinit var expired: HubState.Expired
            val device = device { it.expired().also { page -> expired = page } }
            device.secrets.changes.clear()
            device.door.approves = ACCOUNT_B
            device.signIn(Confirming(ACCOUNT_A, what))
            device.callback()
            device.settle()
            val page = device.state as HubState.Expired
            assertSame(expired.seat, page.seat)
            assertFalse(page.seat.closed)
            assertEquals(LoginNotice.OtherAccount, page.notice)
            assertEquals(1, device.door.revokes)
            assertEquals(emptyList<String>(), device.secrets.changes)
            // The control: without a change to confirm, or as the same account, it is let in.
            device.signIn()
            device.callback()
            device.settle()
            assertEquals(ACCOUNT_B, (device.state as HubState.SignedIn).seat.accountId)
            val same = device { it.expired() }
            same.signIn(Confirming(ACCOUNT_A, what))
            same.callback()
            same.settle()
            assertEquals(ACCOUNT_A, (same.state as HubState.SignedIn).seat.accountId)
        }
    }

    @Test
    fun noStateShowsTheAccount() {
        val device = device { it.expired() }
        val under = device.state as HubState.Expired
        val states =
            listOf(
                under,
                HubState.SecretsClosed(SecretsWhy.Store, under),
                HubState.SigningIn(LoginStage.Waiting, under),
                HubState.SignedIn(under.seat),
                HubState.SigningOut(under, failed = true),
            )
        for (state in states) assertFalse("$state", ACCOUNT_A in "$state")
    }
}
