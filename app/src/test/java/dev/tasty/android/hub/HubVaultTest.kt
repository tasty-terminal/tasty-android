package dev.tasty.android.hub

import dev.tasty.android.net.KeyVaultException.Kind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Who may read, write and delete the wrapped files of a Hub, and what each failure leaves. */
class HubVaultTest {
    private val secrets = Secrets()
    private val logged = ArrayList<String>()
    private val vault = HubVault(secrets) { logged += it }

    private fun files(): Set<String> = secrets.files.keys.toSet()

    /** A seat that signed in as [account], with a data key when [key]. */
    private fun signedIn(
        account: String = A,
        token: String = "token-1",
        key: Boolean = true,
    ): Long {
        val seat = vault.newSeat()
        assertEquals(LoginStore.Stored, vault.saveLogin(seat, account, token.toByteArray()))
        if (key) assertTrue(vault.saveSlotKey(seat, PRINT, KEY))
        return seat
    }

    /** The app starts again: a new vault over the same files. */
    private fun restarted() = HubVault(secrets) { logged += it }

    private fun storedToken(): String? =
        secrets.files[HubVault.LOGIN]?.let { content ->
            HubSecretLayout.login(content)?.use { String(it.refreshToken) }
        }

    private fun <T> found(read: VaultRead<T>): T {
        assertTrue("$read", read is VaultRead.Found)
        return (read as VaultRead.Found<T>).value
    }

    @Test
    fun theLayoutHoldsTheVersionTheAccountAndTheSecret() {
        val login = HubSecretLayout.login(A, byteArrayOf(9, 8))
        assertArrayEquals(byteArrayOf(1, 36) + A.toByteArray() + byteArrayOf(9, 8), login)
        val slotKey = HubSecretLayout.slotKey(A, PRINT, KEY)
        assertArrayEquals(byteArrayOf(1, 36) + A.toByteArray() + PRINT + KEY, slotKey)
        checkNotNull(HubSecretLayout.slotKey(slotKey)).use {
            assertArrayEquals(KEY, it.key)
            assertTrue(it.isFor(A, PRINT))
            assertFalse(it.isFor(B, PRINT))
            assertFalse(it.isFor(A, KEY))
        }
    }

    @Test
    fun contentOfAnotherShapeIsNothing() {
        val login = HubSecretLayout.login(A, byteArrayOf(9))
        val slotKey = HubSecretLayout.slotKey(A, PRINT, KEY)
        val logins =
            mapOf(
                "empty" to ByteArray(0),
                "only a version" to byteArrayOf(1),
                "version 2" to login.copyOf().also { it[0] = 2 },
                "no token" to login.copyOf(login.size - 1),
                "a shorter id" to login.copyOf().also { it[1] = 35 },
                "an id past the end" to login.copyOf().also { it[1] = 127 },
                "a negative length" to login.copyOf().also { it[1] = -1 },
                "not a UUID" to login.copyOf().also { it[2] = 'x'.code.toByte() },
            )
        for ((what, content) in logins) assertNull(what, HubSecretLayout.login(content))
        for (size in listOf(slotKey.size - 1, slotKey.size + 1, 38, 0)) {
            assertNull("$size", HubSecretLayout.slotKey(slotKey.copyOf(size)))
        }
        // The control: the same helpers take the right ones.
        checkNotNull(HubSecretLayout.login(login)).close()
        checkNotNull(HubSecretLayout.slotKey(slotKey)).close()
    }

    @Test
    fun aStoredSignInComesBackAfterARestart() {
        signedIn()
        val again = restarted()
        val seat = again.newSeat()
        // The key belongs to the account of the sign-in, which is read first.
        assertEquals(VaultRead.Missing, again.readSlotKey(seat))
        found(again.readLogin(seat)).use {
            assertEquals(A, it.accountId)
            assertEquals("token-1", String(it.refreshToken))
        }
        found(again.readSlotKey(seat)).use { assertTrue(it.isFor(A, PRINT)) }
        assertEquals(LoginStore.Stored, again.saveLogin(seat, A, "token-2".toByteArray()))
        assertEquals("token-2", storedToken())
        val another = again.newSeat()
        assertThrows(IllegalStateException::class.java) { again.readLogin(another) }
    }

    @Test
    fun aDeviceWithoutASignInHasNone() {
        val seat = vault.newSeat()
        assertEquals(VaultRead.Missing, vault.readLogin(seat))
        assertEquals(SignOut.NotOwner, vault.signOut(seat))
        assertFalse(vault.saveSlotKey(seat, PRINT, KEY))
        // The seat can still sign in.
        assertEquals(LoginStore.Stored, vault.saveLogin(seat, A, "token-1".toByteArray()))
    }

    @Test
    fun aLostKeystoreKeyDeletesBothFilesAndTheAlias() {
        for (kind in listOf(Kind.KeyMissing, Kind.KeyInvalidated)) {
            signedIn()
            secrets.changes.clear()
            secrets.loadFails[HubVault.LOGIN] = failure(kind)
            val again = restarted()
            assertEquals("$kind", VaultRead.KeyLost, again.readLogin(again.newSeat()))
            assertEquals(listOf("delete slot-key", "delete login", "delete alias"), secrets.changes)
            secrets.loadFails.clear()
        }
    }

    @Test
    fun aDamagedFileAloneIsDeleted() {
        for (kind in listOf(Kind.BadFormat, Kind.Unauthentic, Kind.TooLarge, null)) {
            for (name in listOf(HubVault.LOGIN, HubVault.SLOT_KEY)) {
                signedIn()
                secrets.changes.clear()
                if (kind != null) {
                    secrets.loadFails[name] = failure(kind)
                } else {
                    // It unwraps, but not to the layout.
                    secrets.files[name] = byteArrayOf(1, 2, 3)
                }
                val again = restarted()
                val seat = again.newSeat()
                val login = again.readLogin(seat)
                if (name == HubVault.LOGIN) {
                    assertEquals("$kind", VaultRead.Missing, login)
                } else {
                    found(login).close()
                    assertEquals("$kind", VaultRead.Missing, again.readSlotKey(seat))
                }
                assertEquals(listOf("delete $name"), secrets.changes)
                secrets.loadFails.clear()
            }
        }
    }

    @Test
    fun aFailureThatMayPassDeletesNothing() {
        val failures =
            listOf(
                failure(Kind.Keystore) to VaultRead.Locked,
                failure(Kind.Storage) to VaultRead.Failed,
                failure(Kind.InvalidName) to VaultRead.Failed,
                IllegalStateException("other") to VaultRead.Failed,
            )
        signedIn()
        secrets.changes.clear()
        for ((failure, expected) in failures) {
            secrets.loadFails[HubVault.LOGIN] = failure
            val again = restarted()
            val seat = again.newSeat()
            assertEquals("$failure", expected, again.readLogin(seat))
            secrets.loadFails.clear()
            // It passed: the same seat reads the sign-in, and the key fails in the same ways.
            found(again.readLogin(seat)).close()
            secrets.loadFails[HubVault.SLOT_KEY] = failure
            assertEquals("$failure", expected, again.readSlotKey(seat))
            secrets.loadFails.clear()
            found(again.readSlotKey(seat)).close()
        }
        assertEquals(emptyList<String>(), secrets.changes)
        assertEquals(setOf(HubVault.LOGIN, HubVault.SLOT_KEY), files())
    }

    @Test
    fun aDeleteThatFailsAfterABadReadIsAFailedRead() {
        signedIn()
        secrets.loadFails[HubVault.LOGIN] = failure(Kind.Unauthentic)
        secrets.deleteFails += HubVault.LOGIN
        var again = restarted()
        assertEquals(VaultRead.Failed, again.readLogin(again.newSeat()))
        secrets.loadFails[HubVault.LOGIN] = failure(Kind.KeyMissing)
        again = restarted()
        assertEquals(VaultRead.Failed, again.readLogin(again.newSeat()))
        secrets.deleteFails.clear()
        secrets.aliasFails = true
        again = restarted()
        assertEquals(VaultRead.Failed, again.readLogin(again.newSeat()))
    }

    @Test
    fun aNewSignInOfTheSameAccountKeepsTheKeyAndOfAnotherDeletesItFirst() {
        signedIn()
        val same = signedIn(token = "token-2", key = false)
        found(vault.readSlotKey(same)).use { assertTrue(it.isFor(A, PRINT)) }
        secrets.changes.clear()
        val other = signedIn(account = B, token = "token-3", key = false)
        assertEquals(listOf("delete slot-key", "write login"), secrets.changes)
        assertEquals(VaultRead.Missing, vault.readSlotKey(other))
    }

    @Test
    fun aSignInThatCannotMakeRoomIsNotStored() {
        val old = signedIn()
        val seat = vault.newSeat()
        secrets.deleteFails += HubVault.SLOT_KEY
        assertEquals(LoginStore.Failed, vault.saveLogin(seat, B, "token-2".toByteArray()))
        secrets.deleteFails.clear()
        secrets.loadFails[HubVault.SLOT_KEY] = failure(Kind.Keystore)
        assertEquals(LoginStore.SlotKeyLocked, vault.saveLogin(seat, B, "token-2".toByteArray()))
        secrets.loadFails[HubVault.SLOT_KEY] = failure(Kind.Storage)
        assertEquals(LoginStore.SlotKeyUnread, vault.saveLogin(seat, B, "token-2".toByteArray()))
        // Damaged, and it cannot be deleted either.
        secrets.loadFails[HubVault.SLOT_KEY] = failure(Kind.Unauthentic)
        secrets.deleteFails += HubVault.SLOT_KEY
        assertEquals(LoginStore.SlotKeyUnread, vault.saveLogin(seat, B, "token-2".toByteArray()))
        secrets.deleteFails.clear()
        secrets.loadFails.clear()
        assertEquals("token-1", storedToken())
        assertEquals(setOf(HubVault.LOGIN, HubVault.SLOT_KEY), files())
        // The old seat still owns them, and the new one may try again.
        assertEquals(LoginStore.Stored, vault.saveLogin(old, A, "token-1b".toByteArray()))
        assertEquals(LoginStore.Stored, vault.saveLogin(seat, B, "token-2".toByteArray()))
        assertEquals(setOf(HubVault.LOGIN), files())
    }

    @Test
    fun aWriteThatFailsLeavesTheOwnerAndTheOldToken() {
        val seat = signedIn()
        val next = vault.newSeat()
        for ((kind, expected) in mapOf(Kind.Keystore to LoginStore.Locked, Kind.Storage to LoginStore.Failed)) {
            secrets.replaceFails[HubVault.LOGIN] = failure(kind)
            assertEquals(expected, vault.saveLogin(seat, A, "token-2".toByteArray()))
            assertEquals(expected, vault.saveLogin(next, A, "token-3".toByteArray()))
        }
        secrets.replaceFails.clear()
        assertEquals("token-1", storedToken())
        assertEquals(LoginStore.Stored, vault.saveLogin(seat, A, "token-2".toByteArray()))
    }

    @Test
    fun aClosedSeatAndAnAbandonedSignInWriteNothing() {
        val seat = signedIn()
        vault.close(seat)
        secrets.changes.clear()
        assertEquals(LoginStore.Refused, vault.saveLogin(seat, A, "late".toByteArray()))
        assertFalse(vault.saveSlotKey(seat, PRINT, KEY))
        val abandoned = vault.newSeat()
        vault.close(abandoned)
        assertEquals(LoginStore.Refused, vault.saveLogin(abandoned, A, "late".toByteArray()))
        assertEquals(LoginStore.Refused, vault.saveLogin(99, A, "late".toByteArray()))
        assertEquals(emptyList<String>(), secrets.changes)
        assertEquals("token-1", storedToken())
    }

    /** The Hub refuses the refresh token; the file is deleted or not; then the user signs out. */
    @Test
    fun aSignOutAfterAnExpiredSignInDeletesBothFiles() {
        for (restored in listOf(false, true)) {
            for (cleared in listOf(true, false)) {
                signedIn()
                val used = if (restored) restarted() else vault
                val seat = used.newSeat()
                if (restored) {
                    found(used.readLogin(seat)).close()
                } else {
                    assertEquals(LoginStore.Stored, used.saveLogin(seat, A, "token-2".toByteArray()))
                }
                if (!cleared) secrets.deleteFails += HubVault.LOGIN
                assertEquals(cleared, used.clearLogin(seat))
                used.close(seat)
                secrets.deleteFails.clear()
                assertTrue(HubVault.SLOT_KEY in files())
                assertEquals(SignOut.Done, used.signOut(seat))
                assertEquals("restored=$restored cleared=$cleared", emptySet<String>(), files())
            }
        }
    }

    @Test
    fun signingInAgainWithoutASignOutKeepsTheKey() {
        val seat = signedIn()
        assertTrue(vault.clearLogin(seat))
        vault.close(seat)
        val next = signedIn(token = "token-2", key = false)
        found(vault.readSlotKey(next)).close()
    }

    @Test
    fun aSeatThatWasTakenOverDeletesNothing() {
        for (cleared in listOf(true, false)) {
            val old = signedIn()
            if (cleared) assertTrue(vault.clearLogin(old))
            vault.close(old)
            val new = signedIn(token = "token-2")
            secrets.changes.clear()
            assertTrue(vault.clearLogin(old))
            assertTrue(vault.deleteSlotKey(old))
            assertEquals(SignOut.NotOwner, vault.signOut(old))
            assertEquals(SignOut.NotOwner, vault.forget(old))
            assertEquals(LoginStore.Refused, vault.saveLogin(old, A, "late".toByteArray()))
            assertEquals(VaultRead.Missing, vault.readSlotKey(old))
            assertEquals(emptyList<String>(), secrets.changes)
            assertEquals("token-2", storedToken())
            // The control: the seat that took over does delete them.
            assertEquals(SignOut.Done, vault.signOut(new))
            assertEquals(emptySet<String>(), files())
        }
    }

    @Test
    fun aSeatThatSignedOutReachesNoFile() {
        val seat = signedIn()
        assertEquals(SignOut.Done, vault.signOut(seat))
        assertEquals(LoginStore.Refused, vault.saveLogin(seat, A, "late".toByteArray()))
        assertFalse(vault.saveSlotKey(seat, PRINT, KEY))
        assertTrue(vault.clearLogin(seat))
        assertEquals(emptySet<String>(), files())
    }

    @Test
    fun aSignOutSaysWhereItStoppedAndGoesOnTheNextTime() {
        val seat = signedIn()
        secrets.deleteFails += HubVault.SLOT_KEY
        assertEquals(SignOut.SlotKeyLeft, vault.signOut(seat))
        assertEquals(setOf(HubVault.LOGIN, HubVault.SLOT_KEY), files())
        secrets.deleteFails.clear()
        secrets.deleteFails += HubVault.LOGIN
        assertEquals(SignOut.LoginLeft, vault.signOut(seat))
        assertEquals(setOf(HubVault.LOGIN), files())
        // Still signed in: the token goes on being replaced.
        assertEquals(LoginStore.Stored, vault.saveLogin(seat, A, "token-2".toByteArray()))
        secrets.deleteFails.clear()
        assertEquals(SignOut.Done, vault.signOut(seat))
        assertEquals(emptySet<String>(), files())
    }

    @Test
    fun aNewKeyThatCannotBeWrittenLeavesNoOldOne() {
        val seat = signedIn()
        secrets.replaceFails[HubVault.SLOT_KEY] = failure(Kind.Storage)
        assertFalse(vault.saveSlotKey(seat, KEY, PRINT))
        assertEquals(setOf(HubVault.LOGIN), files())
        secrets.replaceFails.clear()
        // An old key that cannot be deleted stays, and no new one is written over it.
        assertTrue(vault.saveSlotKey(seat, PRINT, KEY))
        secrets.deleteFails += HubVault.SLOT_KEY
        assertFalse(vault.saveSlotKey(seat, KEY, PRINT))
        assertFalse(vault.deleteSlotKey(seat))
        found(vault.readSlotKey(seat)).use { assertTrue(it.isFor(A, PRINT)) }
        secrets.deleteFails.clear()
        assertTrue(vault.deleteSlotKey(seat))
        assertEquals(VaultRead.Missing, vault.readSlotKey(seat))
    }

    @Test
    fun aKeyOfAnotherAccountIsDeletedWhenItIsRead() {
        signedIn()
        secrets.files[HubVault.SLOT_KEY] = HubSecretLayout.slotKey(B, PRINT, KEY)
        val again = restarted()
        val seat = again.newSeat()
        found(again.readLogin(seat)).close()
        secrets.deleteFails += HubVault.SLOT_KEY
        assertEquals(VaultRead.Failed, again.readSlotKey(seat))
        secrets.deleteFails.clear()
        assertEquals(VaultRead.Missing, again.readSlotKey(seat))
        assertEquals(setOf(HubVault.LOGIN), files())
    }

    @Test
    fun aProbeReadsTheKeyForNobody() {
        signedIn()
        secrets.changes.clear()
        // Owned by a seat that is open, by one that is closed, and by nobody.
        val closed = HubVault(secrets) { logged += it }
        val seat = closed.newSeat()
        found(closed.readLogin(seat)).close()
        closed.close(seat)
        for (each in listOf(vault, closed, restarted())) {
            secrets.handed.clear()
            found(each.probeSlotKey())
            assertEquals(1, secrets.handed.size)
            assertTrue(secrets.handed.single().all { it == 0.toByte() })
        }
        // The key of another account is not deleted.
        secrets.files[HubVault.SLOT_KEY] = HubSecretLayout.slotKey(B, PRINT, KEY)
        found(vault.probeSlotKey())
        assertEquals(emptyList<String>(), secrets.changes)
        assertEquals(setOf(HubVault.LOGIN, HubVault.SLOT_KEY), files())
        secrets.files.remove(HubVault.SLOT_KEY)
        assertEquals(VaultRead.Missing, vault.probeSlotKey())
    }

    @Test
    fun aProbeDeletesOnlyWhatIsLost() {
        val seat = signedIn()
        secrets.changes.clear()
        for ((kind, expected) in mapOf(Kind.Keystore to VaultRead.Locked, Kind.Storage to VaultRead.Failed)) {
            secrets.loadFails[HubVault.SLOT_KEY] = failure(kind)
            assertEquals("$kind", expected, vault.probeSlotKey())
        }
        assertEquals(emptyList<String>(), secrets.changes)
        secrets.loadFails[HubVault.SLOT_KEY] = failure(Kind.Unauthentic)
        assertEquals(VaultRead.Missing, vault.probeSlotKey())
        assertEquals(listOf("delete slot-key"), secrets.changes)
        secrets.loadFails.clear()
        // The owner is still the seat that signed in.
        assertTrue(vault.saveSlotKey(seat, PRINT, KEY))
        secrets.loadFails[HubVault.SLOT_KEY] = failure(Kind.KeyMissing)
        assertEquals(VaultRead.KeyLost, vault.probeSlotKey())
        assertEquals(emptySet<String>(), files())
    }

    @Test
    fun forgettingDeletesAlsoAKeyWithoutASignIn() {
        signedIn()
        secrets.files.remove(HubVault.LOGIN)
        val again = restarted()
        val seat = again.newSeat()
        assertEquals(VaultRead.Missing, again.readLogin(seat))
        secrets.deleteFails += HubVault.SLOT_KEY
        assertEquals(SignOut.SlotKeyLeft, again.forget(seat))
        secrets.deleteFails.clear()
        // The next try reads the sign-in again.
        assertEquals(VaultRead.Missing, again.readLogin(seat))
        assertEquals(SignOut.Done, again.forget(seat))
        assertEquals(emptySet<String>(), files())
        // With a sign-in, a try that failed can also be repeated from the start.
        signedIn()
        val third = restarted()
        val next = third.newSeat()
        found(third.readLogin(next)).close()
        secrets.deleteFails += HubVault.LOGIN
        assertEquals(SignOut.LoginLeft, third.forget(next))
        secrets.deleteFails.clear()
        found(third.readLogin(next)).close()
        assertEquals(SignOut.Done, third.forget(next))
        assertEquals(emptySet<String>(), files())
    }

    @Test
    fun secretsAreClearedAndNotShown() {
        val seat = signedIn(token = "conspicuous-token")
        val login = found(restarted().run { readLogin(newSeat()) })
        val key = found(vault.readSlotKey(seat))
        secrets.replaceFails[HubVault.LOGIN] = failure(Kind.Storage)
        vault.saveLogin(seat, A, "conspicuous-token".toByteArray())
        secrets.loadFails[HubVault.SLOT_KEY] = failure(Kind.Storage)
        vault.readSlotKey(seat)
        // Every array the vault made or was given by the files is zero again.
        assertTrue("${secrets.handed.size}", secrets.handed.size >= 5)
        for (bytes in secrets.handed) assertTrue(bytes.all { it == 0.toByte() })
        for (shown in listOf("$login", "$key", "${VaultRead.Found(login)}", "${VaultRead.Found(key)}") + logged) {
            for (hidden in listOf("conspicuous", A)) assertFalse(shown, hidden in shown)
        }
        // The control: the failures were logged, by their kind.
        assertEquals(listOf("login could not be written: Storage", "slot-key could not be read: Storage"), logged)
        assertEquals("conspicuous-token", String(login.refreshToken))
        login.close()
        key.close()
        assertTrue(login.refreshToken.all { it == 0.toByte() })
        assertTrue(key.key.all { it == 0.toByte() })
    }

    private companion object {
        const val A = "11111111-2222-4333-8444-555555555555"
        const val B = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
        val PRINT = ByteArray(32) { (it + 1).toByte() }
        val KEY = ByteArray(32) { (it + 101).toByte() }
    }
}
