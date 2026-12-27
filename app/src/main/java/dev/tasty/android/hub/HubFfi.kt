package dev.tasty.android.hub

import android.util.Log
import androidx.annotation.WorkerThread
import uniffi.tasty_account.ApiFailure
import uniffi.tasty_account.ClearOutcome
import uniffi.tasty_account.DataKey
import uniffi.tasty_account.DeviceFailure
import uniffi.tasty_account.DeviceRecord
import uniffi.tasty_account.DocumentFailure
import uniffi.tasty_account.EnvelopeFailure
import uniffi.tasty_account.HubClient
import uniffi.tasty_account.HubLogin
import uniffi.tasty_account.HubSession
import uniffi.tasty_account.HubSetupFailure
import uniffi.tasty_account.KeyState
import uniffi.tasty_account.KeyStateOutcome
import uniffi.tasty_account.KeyStateRequest
import uniffi.tasty_account.LoginCallback
import uniffi.tasty_account.LoginGrant
import uniffi.tasty_account.NextStep
import uniffi.tasty_account.OAuthCode
import uniffi.tasty_account.SaveOutcome
import uniffi.tasty_account.SeenAccount
import uniffi.tasty_account.SeenKeyState
import uniffi.tasty_account.SessionFailure
import uniffi.tasty_account.SettingsDocument
import uniffi.tasty_account.SettingsOverview
import uniffi.tasty_account.SharePassword
import uniffi.tasty_account.SlotContent
import uniffi.tasty_account.SlotContext
import uniffi.tasty_account.SlotKey
import uniffi.tasty_account.SlotSave
import uniffi.tasty_account.TokenFailure
import uniffi.tasty_account.TokenSet
import uniffi.tasty_account.TokenStore
import uniffi.tasty_account.TokenStoreException
import uniffi.tasty_account.TransientFailure
import uniffi.tasty_account.TransientKind
import uniffi.tasty_account.UnconfirmedKind
import uniffi.tasty_account.openSlot
import uniffi.tasty_account.updateDeviceRecord
import java.security.MessageDigest

/** A save for [HubFfi]. The client's answer does not name the slot, so it is kept here. */
internal class FfiSave(
    val slot: Int,
    val save: SlotSave,
) : SaveHandle

/** A change of the key state for [HubFfi]. */
internal class FfiKeyRequest(
    val request: KeyStateRequest,
) : KeyRequestHandle

/**
 * The [HubPort] of the native client. It turns the answers and failures of [session] into the types
 * of the app and decides nothing about them. Whoever made the session closes it.
 *
 * The client gives numbers up to 2^53 - 1 and three slots in order. An answer that breaks this is
 * one that cannot be read, and after a write one that may have been carried out.
 */
internal class HubFfi(
    private val session: HubSession,
) : HubPort {
    @WorkerThread
    override fun overview(): Asked<AccountSeen> = read { session.overview().seen() }

    @WorkerThread
    override fun readSlot(slot: Int): Asked<SlotGot> {
        val number = slotNumber(slot)
        return read { session.readSlot(number).let { SlotGot(it.seen(), it.payload) } }
    }

    @WorkerThread
    override fun saveSlot(save: SaveHandle): SaveAnswer {
        val handle = save as FfiSave
        return write(SaveAnswer::Failed) {
            when (val outcome = session.saveSlot(handle.save)) {
                is SaveOutcome.Saved -> {
                    SaveAnswer.Saved(handle.slot, outcome.generation.counter(), outcome.observed?.seen())
                }

                is SaveOutcome.SlotChanged -> {
                    SaveAnswer.SlotChanged(outcome.current.seen())
                }

                is SaveOutcome.KeyStateChanged -> {
                    SaveAnswer.KeyStateChanged(outcome.current.seen())
                }
            }
        }
    }

    @WorkerThread
    override fun clearSlot(
        slot: Int,
        expectedGeneration: Long,
    ): ClearAnswer {
        val number = slotNumber(slot)
        return write(ClearAnswer::Failed) {
            when (val outcome = session.clearSlot(number, expectedGeneration.toULong())) {
                is ClearOutcome.Cleared -> {
                    ClearAnswer.Cleared(slot, outcome.generation.counter(), outcome.observed?.seen())
                }

                is ClearOutcome.Changed -> {
                    ClearAnswer.Changed(outcome.current.seen(), outcome.maybeApplied)
                }
            }
        }
    }

    @WorkerThread
    override fun replaceKeyState(request: KeyRequestHandle): KeyAnswer {
        val handle = request as FfiKeyRequest
        return write(KeyAnswer::Failed) {
            when (val outcome = session.replaceKeyState(handle.request)) {
                is KeyStateOutcome.Committed -> {
                    KeyAnswer.Committed(
                        outcome.commit.accountRevision.counter(),
                        outcome.commit.keyEpoch.counter(),
                        outcome.commit.generations.map { it.counter() },
                        outcome.observed?.seen(),
                    )
                }

                is KeyStateOutcome.Superseded -> {
                    KeyAnswer.Superseded(outcome.current.seen(), outcome.maybeApplied)
                }
            }
        }
    }

    /**
     * Runs a read, and once more when the answer to a token refresh was lost: the Hub takes the old
     * refresh token for a short time only, so that cannot wait for the next request of the app.
     */
    private fun <T> read(call: () -> T): Asked<T> =
        try {
            val value =
                try {
                    call()
                } catch (e: SessionFailure) {
                    if (!e.refreshAgainNow()) throw e
                    call()
                }
            Asked.Got(value)
        } catch (e: SessionFailure) {
            Asked.Failed(e.unread())
        } catch (_: UnusableAnswer) {
            Asked.Failed(Unread.Unreadable)
        }

    /** Runs a write once; the client repeats it itself where that is safe. */
    private fun <T> write(
        failed: (WriteFailure) -> T,
        call: () -> T,
    ): T =
        try {
            call()
        } catch (e: SessionFailure) {
            failed(e.writeFailure())
        } catch (_: UnusableAnswer) {
            failed(WriteFailure(Unconfirmed.Lost, Unread.Unreadable))
        }
}

/** An answer of the client that has not the form it promises. */
private class UnusableAnswer : Exception()

private fun slotNumber(slot: Int): UByte {
    require(slot in 1..SLOT_COUNT) { "there is no slot $slot" }
    return slot.toUByte()
}

private fun ULong.counter(): Long = if (this <= Long.MAX_VALUE.toULong()) toLong() else throw UnusableAnswer()

private fun SettingsOverview.seen(): AccountSeen {
    val state = keyState?.use { KeyStateSeen(it.json()) }
    if (slots.map { it.slot.toInt() } != (1..SLOT_COUNT).toList()) throw UnusableAnswer()
    return AccountSeen(
        accountId = accountId,
        revision = accountRevision.counter(),
        keyEpoch = keyEpoch.counter(),
        keyState = state,
        slots = slots.map { SlotMark(it.generation.counter(), it.empty, it.size.counter()) },
    )
}

private fun SlotContent.seen(): SlotSeen {
    if (slot.toInt() !in 1..SLOT_COUNT) throw UnusableAnswer()
    return SlotSeen(slot.toInt(), generation.counter(), keyEpoch.counter(), empty = payload == null)
}

/** Whether the refresh token has to be sent again at once, and the Hub did not ask to wait. */
private fun SessionFailure.refreshAgainNow(): Boolean {
    val next = nextStep()
    return next is NextStep.RefreshAgain && next.afterSeconds == null
}

private fun SessionFailure.writeFailure(): WriteFailure =
    if (this is SessionFailure.Unconfirmed) {
        WriteFailure(kind.unconfirmed(), failure.unread())
    } else {
        WriteFailure(null, unread())
    }

private fun UnconfirmedKind.unconfirmed(): Unconfirmed =
    when (this) {
        UnconfirmedKind.SLOT_CONFLICT -> Unconfirmed.SlotConflict

        UnconfirmedKind.ACCOUNT_CONFLICT -> Unconfirmed.AccountConflict

        // Of the last two nothing is known, so the write counts as one that may be in effect.
        UnconfirmedKind.NO_RESPONSE,
        UnconfirmedKind.NOT_READ,
        UnconfirmedKind.OTHER,
        -> Unconfirmed.Lost
    }

private fun SessionFailure.unread(): Unread =
    when (this) {
        is SessionFailure.LoginRequired -> Unread.Expired

        is SessionFailure.Store -> Unread.Store

        is SessionFailure.Refresh -> failure.unread()

        is SessionFailure.Api -> failure.unread()

        is SessionFailure.Unconfirmed,
        is SessionFailure.Other,
        -> Unread.Unreadable
    }

private fun TokenFailure.unread(): Unread =
    when (this) {
        is TokenFailure.Transient -> failure.unread()

        is TokenFailure.OAuth,
        is TokenFailure.WrongHub,
        is TokenFailure.Input,
        is TokenFailure.Other,
        -> Unread.Unreadable
    }

private fun ApiFailure.unread(): Unread =
    when (this) {
        is ApiFailure.Transient -> failure.unread()

        is ApiFailure.Refused -> if (status.toInt() == TOO_MANY_REQUESTS) Unread.Busy else Unread.Unreadable

        is ApiFailure.Input,
        is ApiFailure.Other,
        -> Unread.Unreadable
    }

private fun TransientFailure.unread(): Unread =
    if (retryAfterSeconds != null) {
        Unread.Busy
    } else {
        when (kind) {
            TransientKind.RATE_LIMITED -> Unread.Busy

            TransientKind.NOT_CONNECTED,
            TransientKind.RESPONSE_LOST,
            -> Unread.Offline

            TransientKind.SERVER,
            TransientKind.UNREADABLE,
            TransientKind.OTHER,
            -> Unread.Unreadable
        }
    }

private const val TOO_MANY_REQUESTS = 429

/**
 * Keeps the tokens of one session in [vault], as its [seat]. The session calls it with its own lock
 * held, so nothing here calls the session.
 *
 * When the sign-in expired, [clear] only deletes it. Closing the seat is left to the caller of the
 * session.
 */
internal class HubTokenStore(
    private val vault: HubVault,
    private val seat: Long,
) : TokenStore {
    /**
     * Why the last [save] stored nothing; null when it did. A failure of the session carries this
     * only as text.
     */
    @Volatile
    var lastFailure: LoginStore? = null
        private set

    @Volatile
    private var closed = false

    /** From now on this neither stores nor deletes anything. */
    fun close() {
        closed = true
    }

    override fun save(tokens: TokenSet) {
        val end = tokens.use { if (closed) LoginStore.Refused else store(it) }
        if (end == LoginStore.Stored) {
            lastFailure = null
        } else {
            lastFailure = end
            throw TokenStoreException.Failed("the sign-in was not stored ($end)")
        }
    }

    private fun store(tokens: TokenSet): LoginStore {
        val refreshToken = tokens.refreshToken()
        try {
            return vault.saveLogin(seat, tokens.accountId(), refreshToken)
        } finally {
            refreshToken.fill(0)
        }
    }

    override fun clear() {
        if (!closed && !vault.clearLogin(seat)) {
            throw TokenStoreException.Failed("the sign-in was not deleted")
        }
    }
}

private class FfiLogin(
    private val login: HubLogin,
) : LoginHandle {
    override val url: String
        get() = login.authorizeUrl()

    override fun ended(): Boolean = login.isEnded()

    override fun check(uri: String): CallbackCheck =
        when (val callback = login.checkCallback(uri)) {
            is LoginCallback.Approved -> CallbackCheck.Approved(FfiGrant(callback.grant))
            is LoginCallback.Refused -> CallbackCheck.Refused(callback.accessDenied)
            LoginCallback.Ignored -> CallbackCheck.Ignored
            LoginCallback.Ended -> CallbackCheck.Ended
        }

    override fun close() = login.close()
}

private class FfiGrant(
    val grant: LoginGrant,
) : GrantHandle {
    override fun close() = grant.close()
}

private class FfiTokens(
    val tokens: TokenSet,
) : TokensHandle {
    override fun close() = tokens.close()
}

/**
 * The [HubDoor] of the native client, for the Hub of [client] and its [vault]. It logs only what kind
 * of failure came: the texts of the client can have what the Hub wrote.
 */
internal class HubFfiDoor(
    private val client: HubClient,
    private val vault: HubVault,
) : HubDoor {
    override fun startLogin(): LoginHandle? =
        try {
            FfiLogin(client.startLogin())
        } catch (e: HubSetupFailure) {
            log("a sign-in could not be started", e)
            null
        }

    @WorkerThread
    override fun exchange(
        grant: GrantHandle,
        deviceName: String?,
    ): Exchanged =
        try {
            val tokens = tokens((grant as FfiGrant).grant, deviceName)
            Exchanged.Got(FfiTokens(tokens), tokens.accountId())
        } catch (e: TokenFailure) {
            log("no tokens came", e)
            Exchanged.Failed(e.why())
        } catch (e: Exception) {
            log("no tokens came", e)
            Exchanged.Failed(ExchangeFailure.Other)
        }

    /** A name that the client refuses was not sent, and the grant can be used again without it. */
    private fun tokens(
        grant: LoginGrant,
        deviceName: String?,
    ): TokenSet =
        try {
            client.exchangeCode(grant, deviceName)
        } catch (e: TokenFailure.Input) {
            if (deviceName == null) throw e
            client.exchangeCode(grant, null)
        }

    @WorkerThread
    override fun start(
        tokens: TokensHandle,
        vaultSeat: Long,
    ): Started {
        val store = HubTokenStore(vault, vaultSeat)
        return try {
            Started.Open(open(HubSession.start(client, (tokens as FfiTokens).tokens, store), store))
        } catch (e: Exception) {
            log("the sign-in was not stored", e)
            Started.NotStored(store.lastFailure ?: LoginStore.Failed)
        }
    }

    @WorkerThread
    override fun restore(
        login: StoredLogin,
        vaultSeat: Long,
    ): OpenSession? {
        val store = HubTokenStore(vault, vaultSeat)
        return try {
            open(HubSession.restore(client, login.accountId, login.refreshToken, store), store)
        } catch (e: HubSetupFailure) {
            log("the stored sign-in is not one", e)
            null
        }
    }

    private fun open(
        session: HubSession,
        store: HubTokenStore,
    ) = OpenSession(HubFfi(session), store::lastFailure, { signOut(session, store) }) {
        store.close()
        session.close()
    }

    /**
     * With the store closed first, the tokens of a refresh that ends meanwhile are not stored, and
     * the client has the Hub revoke those instead of the old ones.
     */
    @WorkerThread
    private fun signOut(
        session: HubSession,
        store: HubTokenStore,
    ): Boolean =
        try {
            store.close()
            val failure = session.logout().revokeFailure
            if (failure != null) log("the sign-in was not revoked", failure)
            failure == null
        } catch (e: Exception) {
            log("the sign-in was not revoked", e)
            false
        }

    @WorkerThread
    override fun revoke(tokens: TokensHandle) {
        try {
            client.revoke((tokens as FfiTokens).tokens)
        } catch (e: Exception) {
            log("the tokens were not revoked", e)
        }
    }

    private fun log(
        what: String,
        failure: Exception,
    ) {
        Log.w(TAG, "$what: ${failure.javaClass.simpleName}")
    }

    private companion object {
        const val TAG = "HubDoor"
    }
}

private fun TokenFailure.why(): ExchangeFailure =
    when (this) {
        is TokenFailure.Transient -> {
            if (failure.kind == TransientKind.NOT_CONNECTED) ExchangeFailure.Offline else ExchangeFailure.Other
        }

        is TokenFailure.OAuth -> {
            if (code is OAuthCode.InvalidGrant) ExchangeFailure.InvalidGrant else ExchangeFailure.Other
        }

        is TokenFailure.WrongHub,
        is TokenFailure.Input,
        is TokenFailure.Other,
        -> {
            ExchangeFailure.Other
        }
    }

private class FfiKey(
    val key: DataKey,
) : KeyHandle {
    override fun export(): ByteArray = key.exportBytes()

    override fun close() = key.close()
}

/**
 * The [HubEnvelope] of the native library. Like [HubFfiDoor] it logs only what kind of failure came.
 */
internal class FfiEnvelope : HubEnvelope {
    @WorkerThread
    override fun keyState(seen: KeyStateSeen): KeyStateRead =
        try {
            KeyState.parse(seen.json).use { state ->
                // Its own text, not the one that was received: that can have the fields in any order.
                val text = state.json().toByteArray(Charsets.UTF_8)
                val fingerprint = MessageDigest.getInstance("SHA-256").digest(text)
                KeyStateRead.Parsed(state.mode(), state.keyEpoch().toLong(), fingerprint)
            }
        } catch (e: EnvelopeFailure.UnsupportedKeyStateVersion) {
            log("the key state is newer than this app", e)
            KeyStateRead.Newer
        } catch (e: EnvelopeFailure) {
            log("the key state cannot be used", e)
            KeyStateRead.Bad
        }

    @WorkerThread
    override fun judge(
        record: DeviceRecord?,
        keyState: KeyStateRead.Parsed?,
        generations: List<Long?>,
    ): Judgement {
        val seen =
            SeenAccount(
                keyState?.let { SeenKeyState(it.mode, it.keyEpoch.toULong()) },
                generations.map { it?.toULong() },
            )
        return try {
            Judgement.Accepted(updateDeviceRecord(record, seen))
        } catch (e: DeviceFailure) {
            log("the account is not as this device remembers it", e)
            e.judgement()
        }
    }

    @WorkerThread
    override fun dataKey(bytes: ByteArray): KeyHandle? =
        try {
            FfiKey(DataKey.fromBytes(bytes))
        } catch (e: EnvelopeFailure) {
            log("the stored data key is not one", e)
            null
        }

    @WorkerThread
    override fun unlock(
        keyState: KeyStateSeen,
        accountId: String,
        passphrase: ByteArray,
    ): Unlocked =
        try {
            KeyState.parse(keyState.json).use { state ->
                SharePassword.fromUtf8(passphrase).use { typed ->
                    Unlocked.Key(FfiKey(state.unlockWithPassword(accountId, typed)))
                }
            }
        } catch (_: EnvelopeFailure.AuthenticationFailed) {
            Unlocked.Wrong
        } catch (e: EnvelopeFailure.KdfFailed) {
            log("the data key was not computed", e)
            Unlocked.NoMemory
        } catch (e: EnvelopeFailure) {
            log("the data key was not unlocked", e)
            Unlocked.Failed
        }

    @WorkerThread
    override fun open(
        accountId: String,
        seen: SlotSeen,
        encrypted: Boolean,
        key: KeyHandle?,
        payload: ByteArray,
    ): Unsealed {
        val context =
            SlotContext(accountId, seen.number.toUByte(), seen.keyEpoch.toULong(), seen.generation.toULong())
        return try {
            val document =
                when {
                    !encrypted -> openSlot(SlotKey.Plain, context, payload)
                    key != null -> openSlot(SlotKey.Encrypted((key as FfiKey).key), context, payload)
                    else -> DataKey.fromBytes(NO_KEY).use { openSlot(SlotKey.Encrypted(it), context, payload) }
                }
            Unsealed.Document(document)
        } catch (e: EnvelopeFailure.UnsupportedEnvelopeVersion) {
            log("a slot is newer than this app", e)
            Unsealed.NewerVersion
        } catch (e: EnvelopeFailure.AuthenticationFailed) {
            // Without its key that is no news.
            if (key != null) log("a slot does not open", e)
            Unsealed.NotAuthentic
        } catch (e: EnvelopeFailure) {
            log("a slot cannot be used", e)
            Unsealed.Mismatch
        }
    }

    @WorkerThread
    override fun head(document: ByteArray): HeadRead =
        try {
            val header = SettingsDocument.parse(document).use { it.header() }
            HeadRead.Good(DocumentHead(header.createdAt, header.deviceName, header.slotName))
        } catch (e: DocumentFailure.NewerVersion) {
            log("the document of a slot is newer than this app", e)
            HeadRead.Newer
        } catch (e: DocumentFailure) {
            log("the document of a slot cannot be used", e)
            HeadRead.Bad
        }

    private fun log(
        what: String,
        failure: Exception,
    ) {
        Log.w(TAG, "$what: ${failure.javaClass.simpleName}")
    }

    private companion object {
        const val TAG = "HubEnvelope"

        /** Opens nothing. */
        val NO_KEY = ByteArray(HubSecretLayout.KEY_LEN)
    }
}

private fun DeviceFailure.judgement(): Judgement =
    when (this) {
        is DeviceFailure.SlotRollback -> Judgement.SlotOlder(slot.toInt())

        is DeviceFailure.KeyStateMissing -> Judgement.Refused(Refusal.Missing)

        is DeviceFailure.KeyEpochRollback -> Judgement.Refused(Refusal.Stale)

        is DeviceFailure.PlainInSameEpoch -> Judgement.Refused(Refusal.PlainClaim)

        is DeviceFailure.InvalidInput,
        is DeviceFailure.Other,
        -> Judgement.Invalid
    }
