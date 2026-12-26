package dev.tasty.android.hub

import dev.tasty.android.net.KeyVaultException.Kind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A new sign-in that the device could not keep, from each page it can start from: the signed-out one,
 * the one of a sign-in that expired, and the one that asks to confirm a change.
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

    /** The states that [act] leads through, one for each step. */
    private fun AccountDevice.seen(act: AccountDevice.() -> Unit): List<HubState> {
        val states = ArrayList<HubState>()
        door.duringStart = { states += state }
        act()
        return states + state
    }
}
