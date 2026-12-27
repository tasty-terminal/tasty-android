package dev.tasty.android.hub

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_account.AccountMode
import uniffi.tasty_account.AccountSnapshot
import uniffi.tasty_account.DeviceRecord
import uniffi.tasty_account.KeyState
import uniffi.tasty_account.SaveInfo
import uniffi.tasty_account.SettingsDocument
import uniffi.tasty_account.SharePassword
import uniffi.tasty_account.SlotContext
import uniffi.tasty_account.SlotKey
import uniffi.tasty_account.SlotSnapshot
import uniffi.tasty_account.enablePassword
import uniffi.tasty_account.sealSlot

/** Keys, envelopes, documents and the judging of an account with the native library. */
@RunWith(AndroidJUnit4::class)
class HubReadingFfiTest {
    private val envelope = FfiEnvelope()

    private fun parsed(json: String) = envelope.keyState(KeyStateSeen(json)) as KeyStateRead.Parsed

    /** An account with a passphrase, and what its slots have: a document in the first, nothing else. */
    private class Encrypted(
        val keyState: String,
        val payloads: List<ByteArray?>,
        val dataKey: ByteArray,
    )

    private fun document(): ByteArray =
        SettingsDocument.create(SaveInfo("1.0", 60uL, "a device", "a slot"), emptyList()).use { it.bytes() }

    /** Turns the passphrase of a plain account on, whose slots are at the generations 4, 5 and 2. */
    private fun encrypt(document: ByteArray = document()): Encrypted {
        val content = sealSlot(SlotKey.Plain, SlotContext(ACCOUNT, 1u, 1uL, 4uL), document)
        return KeyState.parse(PLAIN_KEY_STATE).use { plain ->
            SharePassword.fromUtf8(PASSPHRASE.toByteArray()).use { typed ->
                val slots = listOf(SlotSnapshot(4uL, content), SlotSnapshot(5uL, null), SlotSnapshot(2uL, null))
                enablePassword(AccountSnapshot(ACCOUNT, plain, slots), typed).use { change ->
                    Encrypted(
                        change.keyState().use { it.json() },
                        change.slots().map { it.payload },
                        checkNotNull(change.dataKey()).use { it.exportBytes() },
                    )
                }
            }
        }
    }

    @Test
    fun aKeyStateIsReadOrSaysWhyNot() {
        val plain = parsed(PLAIN_KEY_STATE)
        assertEquals(AccountMode.PLAIN, plain.mode)
        assertEquals(1L, plain.keyEpoch)
        assertEquals(HubSecretLayout.KEY_LEN, plain.fingerprint.size)
        assertEquals(KeyStateRead.Newer, envelope.keyState(KeyStateSeen("""{"v":2,"mode":"other"}""")))
        for (bad in listOf("", "[]", """{"v":1,"mode":"other","key_epoch":1}""", """{"v":1,"mode":"encrypted"}""")) {
            assertEquals(bad, KeyStateRead.Bad, envelope.keyState(KeyStateSeen(bad)))
        }
    }

    @Test
    fun theOrderOfTheFieldsDoesNotChangeTheFingerprint() {
        val text = encrypt().keyState
        val fields = JSONObject(text)
        val turned =
            fields
                .keys()
                .asSequence()
                .toList()
                .reversed()
        val other = turned.joinToString(",", "{", "}") { "\"$it\":" + quoted(fields.get(it)) }
        assertFalse(text == other)
        assertArrayEquals(parsed(text).fingerprint, parsed(other).fingerprint)
        // The control: another key state of the same epoch.
        assertFalse(parsed(text).fingerprint.contentEquals(parsed(encrypt().keyState).fingerprint))
    }

    private fun quoted(value: Any): String = if (value is String) JSONObject.quote(value) else value.toString()

    @Test
    fun anAccountIsJudgedByTheRecord() {
        val record = DeviceRecord(AccountMode.ENCRYPTED, 2uL, listOf(4uL, null, 1uL))

        fun keys(
            mode: AccountMode,
            epoch: Long,
        ) = KeyStateRead.Parsed(mode, epoch, ByteArray(HubSecretLayout.KEY_LEN))
        val same = keys(AccountMode.ENCRYPTED, 2)
        val now = listOf<Long?>(5, 6, 1)
        val kept = DeviceRecord(AccountMode.ENCRYPTED, 2uL, listOf(5uL, 6uL, 1uL))
        assertEquals(Judgement.Accepted(kept), envelope.judge(record, same, now))
        assertEquals(Judgement.Accepted(kept), envelope.judge(null, same, now))
        assertEquals(Judgement.Accepted(null), envelope.judge(null, null, listOf(0, 0, 0)))
        assertEquals(Judgement.SlotOlder(1), envelope.judge(record, same, listOf(3, 6, 0)))
        assertEquals(Judgement.SlotOlder(3), envelope.judge(record, same, listOf(null, 6, 0)))
        // A slot that is left out keeps the generation that was seen.
        val masked = DeviceRecord(AccountMode.ENCRYPTED, 2uL, listOf(4uL, 6uL, 1uL))
        assertEquals(Judgement.Accepted(masked), envelope.judge(record, same, listOf(null, 6, null)))
        assertEquals(Judgement.Refused(Refusal.Missing), envelope.judge(record, null, now))
        assertEquals(Judgement.Refused(Refusal.Stale), envelope.judge(record, keys(AccountMode.ENCRYPTED, 1), now))
        val plain = keys(AccountMode.PLAIN, 2)
        assertEquals(Judgement.Refused(Refusal.PlainClaim), envelope.judge(record, plain, now))
        assertTrue(envelope.judge(record, keys(AccountMode.PLAIN, 3), now) is Judgement.Accepted)
        assertEquals(Judgement.Invalid, envelope.judge(record, same, listOf(1)))
    }

    @Test
    fun aSlotOpensOnlyWithItsKeyAndItsPlace() {
        val account = encrypt()
        val payload = checkNotNull(account.payloads[0])
        val seen = SlotSeen(1, 5, 2, empty = false)
        val plain = sealSlot(SlotKey.Plain, SlotContext(ACCOUNT, 1u, 2uL, 5uL), document())

        fun open(
            key: KeyHandle?,
            bytes: ByteArray = payload,
            encrypted: Boolean = true,
            at: SlotSeen = seen,
        ) = envelope.open(ACCOUNT, at, encrypted, key, bytes)

        checkNotNull(envelope.dataKey(account.dataKey)).use { key ->
            assertArrayEquals(account.dataKey, key.export())
            assertArrayEquals(document(), (open(key) as Unsealed.Document).bytes)
            assertEquals(Unsealed.NotAuthentic, open(key, at = seen.copy(generation = 6)))
            assertEquals(Unsealed.NotAuthentic, open(key, at = seen.copy(number = 2)))
            assertEquals(Unsealed.Mismatch, open(key, plain))
        }
        checkNotNull(envelope.dataKey(ByteArray(HubSecretLayout.KEY_LEN) { 1 })).use { other ->
            assertEquals(Unsealed.NotAuthentic, open(other))
        }
        // Without a key the format still shows. The version follows the magic, which has four bytes.
        val newer = payload.copyOf().also { it[4] = 9 }
        assertEquals(Unsealed.NotAuthentic, open(null))
        assertEquals(Unsealed.NewerVersion, open(null, newer))
        assertEquals(Unsealed.Mismatch, open(null, plain))
        assertEquals(Unsealed.Mismatch, open(null, byteArrayOf(1)))
        assertArrayEquals(document(), (open(null, plain, encrypted = false) as Unsealed.Document).bytes)
        assertEquals(Unsealed.Mismatch, open(null, encrypted = false))
        assertNull(envelope.dataKey(ByteArray(3)))
    }

    @Test
    fun theHeadOfADocumentIsReadOrSaysWhyNot() {
        val head = (envelope.head(document()) as HeadRead.Good).head
        assertEquals("a device", head.deviceName)
        assertEquals("a slot", head.slotName)
        assertEquals("1970-01-01T00:01:00Z", head.createdAt)
        val newer = String(document()).replace(Regex("(?m)^version = 1$"), "version = 99")
        assertFalse(newer == String(document()))
        assertEquals(HeadRead.Newer, envelope.head(newer.toByteArray()))
        assertEquals(HeadRead.Bad, envelope.head("x".toByteArray()))
    }

    @Test
    fun onlyTheRightPassphraseUnlocks() {
        val account = encrypt()
        val state = KeyStateSeen(account.keyState)

        fun unlock(
            text: String,
            keyState: KeyStateSeen = state,
        ) = envelope.unlock(keyState, ACCOUNT, text.toByteArray())
        (unlock(PASSPHRASE) as Unlocked.Key).key.use { assertArrayEquals(account.dataKey, it.export()) }
        assertEquals(Unlocked.Wrong, unlock("another passphrase"))
        assertEquals(Unlocked.Failed, unlock(PASSPHRASE, KeyStateSeen(PLAIN_KEY_STATE)))
    }

    @Test
    fun aPassphraseOpensTheSlotsOfTheHub() {
        val account = encrypt()
        FakeHub().use { hub ->
            hub.change {
                keyState = account.keyState
                slots = listOf(5L, 6L, 3L).zip(account.payloads, ::FakeSlot)
            }
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val device = SignInDevice(hub, app, stored = "refresh-0")
            device.use {
                val locked = listOf(SlotLook.Locked, SlotLook.Empty, SlotLook.Empty)
                val open = listOf(SlotLook.Open, SlotLook.Empty, SlotLook.Empty)
                assertEquals(locked, device.read())
                val record = DeviceRecord(AccountMode.ENCRYPTED, 2uL, listOf(5uL, 6uL, 3uL))
                assertEquals(record, device.remembered.accounts[ACCOUNT]?.seen)

                device.unlock("another passphrase")
                assertEquals(UnlockStage.Wrong, device.page().unlock)
                assertEquals(locked, device.looks())
                hub.forgetRequests()
                device.unlock(PASSPHRASE)
                assertEquals(UnlockStage.None, device.page().unlock)
                assertEquals(open, device.looks())
                assertEquals(emptyList<Route>(), hub.routes())
                assertTrue(HubVault.SLOT_KEY in device.secrets.files)
                assertEquals(
                    "a slot",
                    device
                        .view()
                        .shapes[0]
                        .head
                        ?.slotName,
                )
                assertEquals(open, device.read())

                // The app starts again with the key it stored.
                val key = device.secrets.files.getValue(HubVault.SLOT_KEY)
                SignInDevice(hub, app, stored = hub.change { refresh }).use { next ->
                    next.secrets.files[HubVault.SLOT_KEY] = key
                    assertEquals(open, next.read())
                }
            }
        }
    }

    private fun SignInDevice.page() = account.state.value as HubState.SignedIn

    private fun SignInDevice.view() = checkNotNull(checkNotNull(page().slots.last).view)

    private fun SignInDevice.looks() = view().shapes.map { it.look }

    private fun SignInDevice.read(): List<SlotLook> {
        onMain { account.read() }
        waitUntil("the account is read") { page().slots is SlotsState.Read }
        return looks()
    }

    private fun SignInDevice.unlock(passphrase: String) {
        onMain { account.unlock(passphrase.toCharArray()) }
        waitUntil("the passphrase was tried") { page().unlock != UnlockStage.Working }
    }

    private companion object {
        const val PASSPHRASE = "a passphrase for the test"
    }
}
