package dev.tasty.android.hub

import androidx.annotation.WorkerThread
import uniffi.tasty_account.AccountMode
import uniffi.tasty_account.DeviceRecord

/** A save that is ready to be sent: the bytes and the slot generation they were made for. */
internal interface SaveHandle

/** A change of the key state that is ready to be sent. */
internal interface KeyRequestHandle

/**
 * The session of one sign-in with the Hub, without the types of the native client; a test puts its
 * own here. Only the line of a [HubSeat] calls it.
 *
 * Every call blocks until the Hub answered or the client gave up, which can take minutes. The client
 * calls the token store with its own lock held, so never call this with [HubVault.lock] held.
 */
internal interface HubPort {
    @WorkerThread
    fun overview(): Asked<AccountSeen>

    @WorkerThread
    fun readSlot(slot: Int): Asked<SlotGot>

    @WorkerThread
    fun saveSlot(save: SaveHandle): SaveAnswer

    @WorkerThread
    fun clearSlot(
        slot: Int,
        expectedGeneration: Long,
    ): ClearAnswer

    @WorkerThread
    fun replaceKeyState(request: KeyRequestHandle): KeyAnswer
}

/** One attempt to sign in with the browser. The one who holds it closes it. */
internal interface LoginHandle : AutoCloseable {
    /** The address to open. It belongs to this attempt, so it is never logged. */
    val url: String

    /** Whether it can no longer succeed. Also true once [check] gave an answer. */
    fun ended(): Boolean

    /** Checks [uri], which came back to the app and is never logged. */
    fun check(uri: String): CallbackCheck
}

/** An approval, which can be exchanged once. */
internal interface GrantHandle : AutoCloseable

/** The tokens of a new sign-in. */
internal interface TokensHandle : AutoCloseable

/** What came for an approval. */
internal sealed interface Exchanged {
    /** Whoever gets it closes [tokens]. */
    class Got(
        val tokens: TokensHandle,
        val accountId: String,
    ) : Exchanged

    data class Failed(
        val why: ExchangeFailure,
    ) : Exchanged
}

/** A session with the Hub, until it is closed. */
internal class OpenSession(
    val port: HubPort,
    /** Why the last tokens were not stored, for an answer with [Unread.Store]; null when they were. */
    val storeFailure: () -> LoginStore?,
    private val signOut: () -> Boolean,
    private val end: () -> Unit,
) : AutoCloseable {
    /**
     * Asks the Hub once to end the sign-in; false when it did not confirm that. For after its files
     * were deleted: it stores and deletes nothing. It waits for a token refresh that is under way,
     * and blocks, so never call it with [HubVault.lock] held. [close] is still to be called.
     */
    @WorkerThread
    fun signOut(): Boolean = signOut.invoke()

    override fun close() = end()
}

/** What came of storing the tokens of a new sign-in. */
internal sealed interface Started {
    class Open(
        val session: OpenSession,
    ) : Started

    data class NotStored(
        val why: LoginStore,
    ) : Started
}

/**
 * The way into one Hub, without the types of the native client; a test puts its own here. What
 * blocks must not be called with [HubVault.lock] held.
 */
internal interface HubDoor {
    /** Null when the device cannot start one. Does not ask the Hub. */
    fun startLogin(): LoginHandle?

    /** Exchanges [grant] once. The Hub shows [deviceName] in its list of apps; null sends none. */
    @WorkerThread
    fun exchange(
        grant: GrantHandle,
        deviceName: String?,
    ): Exchanged

    /** Stores [tokens] as the [vaultSeat] of the [HubVault], and begins a session with them. */
    @WorkerThread
    fun start(
        tokens: TokensHandle,
        vaultSeat: Long,
    ): Started

    /** Goes on with a stored sign-in, without asking the Hub; null when its token has not the form of one. */
    @WorkerThread
    fun restore(
        login: StoredLogin,
        vaultSeat: Long,
    ): OpenSession?

    /** Tells the Hub once to forget [tokens]. Nobody hears whether it did. */
    @WorkerThread
    fun revoke(tokens: TokensHandle)
}

/** The data key of the slots. The one who holds it closes it. */
internal interface KeyHandle : AutoCloseable {
    /** Its bytes, which the caller clears. */
    fun export(): ByteArray
}

/** What a key state says. */
internal sealed interface KeyStateRead {
    class Parsed(
        val mode: AccountMode,
        val keyEpoch: Long,
        /** The same for every text of the same key state ([StoredSlotKey.isFor]). */
        val fingerprint: ByteArray,
    ) : KeyStateRead {
        val encrypted: Boolean
            get() = mode == AccountMode.ENCRYPTED
    }

    /** A newer version of the app wrote it. */
    data object Newer : KeyStateRead

    data object Bad : KeyStateRead
}

/** What comparing an account with the record of this device gave. */
internal sealed interface Judgement {
    data class Accepted(
        /** The record from now on; null when the account has no key state. */
        val kept: DeviceRecord?,
    ) : Judgement

    /** This slot is older than the record. Only the first one is named. */
    data class SlotOlder(
        val slot: Int,
    ) : Judgement

    data class Refused(
        val why: Refusal,
    ) : Judgement

    /** The record or the account is not valid, which says nothing about its age. */
    data object Invalid : Judgement
}

/** What unlocking the data key with a passphrase gave. */
internal sealed interface Unlocked {
    /** Whoever gets it closes [key]. */
    class Key(
        val key: KeyHandle,
    ) : Unlocked

    data object Wrong : Unlocked

    /** The device did not have the memory the computation needs. */
    data object NoMemory : Unlocked

    data object Failed : Unlocked
}

/** What opening the content of a slot gave. */
internal sealed interface Unsealed {
    /** The bytes of the document, which the caller clears. */
    class Document(
        val bytes: ByteArray,
    ) : Unsealed

    data object NewerVersion : Unsealed

    /** The key is another one, or the content was changed. */
    data object NotAuthentic : Unsealed

    /** It is not an envelope of the mode of the account. */
    data object Mismatch : Unsealed
}

/** What the head of a document gave. */
internal sealed interface HeadRead {
    class Good(
        val head: DocumentHead,
    ) : HeadRead

    data object Newer : HeadRead

    data object Bad : HeadRead
}

/** The keys, envelopes and documents, without the types of the native library. It asks no Hub. */
internal interface HubEnvelope {
    @WorkerThread
    fun keyState(seen: KeyStateSeen): KeyStateRead

    /** Compares an account with [record]. [generations] has null for a slot that is left out. */
    @WorkerThread
    fun judge(
        record: DeviceRecord?,
        keyState: KeyStateRead.Parsed?,
        generations: List<Long?>,
    ): Judgement

    /** The key with [bytes], which stay the caller's; null when they are not one. */
    @WorkerThread
    fun dataKey(bytes: ByteArray): KeyHandle?

    /** Takes up to seconds and 256 MiB. [passphrase] is UTF-8 and stays the caller's. */
    @WorkerThread
    fun unlock(
        keyState: KeyStateSeen,
        accountId: String,
        passphrase: ByteArray,
    ): Unlocked

    /**
     * Opens the [payload] that the slot [seen] has. Without a [key] an encrypted one is
     * [Unsealed.NotAuthentic] at best, which still tells whether its format is known.
     */
    @WorkerThread
    fun open(
        accountId: String,
        seen: SlotSeen,
        encrypted: Boolean,
        key: KeyHandle?,
        payload: ByteArray,
    ): Unsealed

    @WorkerThread
    fun head(document: ByteArray): HeadRead
}

/** The answer to a read. */
internal sealed interface Asked<out T> {
    data class Got<T>(
        val value: T,
    ) : Asked<T>

    data class Failed(
        val why: Unread,
    ) : Asked<Nothing>
}

/** How the Hub answered a write that may be in effect all the same. */
internal enum class Unconfirmed {
    /** A sending got no usable answer. */
    Lost,

    /** The Hub refused the only sending, because the slot was not at the expected generation. */
    SlotConflict,

    /** The Hub refused the only sending, because the account was not in the expected state. */
    AccountConflict,
}

/** Why a write did not come to an answer. */
internal data class WriteFailure(
    /** Null when this call changed nothing for sure. */
    val unconfirmed: Unconfirmed?,
    /** Why the write failed, or with [unconfirmed] why its end could not be found out. */
    val why: Unread,
)

/** The answer to a save. */
internal sealed interface SaveAnswer {
    data class Saved(
        val slot: Int,
        val generation: Long,
        /** What the client read when the first answer was lost; null when the Hub confirmed the save itself. */
        val observed: SlotSeen?,
    ) : SaveAnswer

    /** The slot was not at the expected generation. */
    data class SlotChanged(
        val current: SlotSeen,
    ) : SaveAnswer

    /** The key state was not the expected one. */
    data class KeyStateChanged(
        val current: AccountSeen,
    ) : SaveAnswer

    data class Failed(
        val failure: WriteFailure,
    ) : SaveAnswer
}

/** The answer to emptying a slot. */
internal sealed interface ClearAnswer {
    data class Cleared(
        val slot: Int,
        val generation: Long,
        /** What the client read when the first answer was lost; null when the Hub confirmed it itself. */
        val observed: AccountSeen?,
    ) : ClearAnswer

    data class Changed(
        val current: AccountSeen,
        /** Whether the slot may have been emptied before it changed again. */
        val maybeApplied: Boolean,
    ) : ClearAnswer

    data class Failed(
        val failure: WriteFailure,
    ) : ClearAnswer
}

/** The answer to a change of the key state. */
internal sealed interface KeyAnswer {
    data class Committed(
        val revision: Long,
        val keyEpoch: Long,
        /** Of every slot, slot 1 first. */
        val generations: List<Long>,
        /** What the client read when the first answer was lost; null when the Hub confirmed it itself. */
        val observed: AccountSeen?,
    ) : KeyAnswer

    data class Superseded(
        val current: AccountSeen,
        /** Whether the change may have been applied before the account changed again. */
        val maybeApplied: Boolean,
    ) : KeyAnswer

    data class Failed(
        val failure: WriteFailure,
    ) : KeyAnswer
}

/** What the answer to [HubPort.overview] showed. */
@JvmName("observedAccount")
internal fun Asked<AccountSeen>.observed(): List<Observed> =
    when (this) {
        is Asked.Got -> listOf(Observed.Account(value))
        is Asked.Failed -> listOf(why.observed())
    }

/** What the answer to [HubPort.readSlot] showed. */
@JvmName("observedSlot")
internal fun Asked<SlotGot>.observed(): List<Observed> =
    when (this) {
        is Asked.Got -> listOf(Observed.Slot(value.seen))
        is Asked.Failed -> listOf(why.observed())
    }

private fun Unread.observed(): Observed =
    when (this) {
        Unread.Unreadable -> Observed.Unsure

        Unread.Expired,
        Unread.Store,
        Unread.Offline,
        Unread.Busy,
        -> Observed.Nothing
    }

/**
 * What the answer showed. After anything but a success that the Hub confirmed itself, the client may
 * also have read a state that it does not hand on, so [Observed.Unsure] is always with it.
 */
internal fun SaveAnswer.observed(): List<Observed> =
    when (this) {
        is SaveAnswer.Saved -> {
            if (observed == null) {
                listOf(Observed.Saved(slot, generation))
            } else {
                listOf(Observed.Slot(observed), Observed.Unsure)
            }
        }

        is SaveAnswer.SlotChanged -> {
            listOf(Observed.Slot(current), Observed.Unsure)
        }

        is SaveAnswer.KeyStateChanged -> {
            listOf(Observed.Account(current), Observed.Unsure)
        }

        is SaveAnswer.Failed -> {
            listOf(Observed.Unsure)
        }
    }

/** What the answer showed, by the rule of [SaveAnswer.observed]. */
internal fun ClearAnswer.observed(): List<Observed> =
    when (this) {
        is ClearAnswer.Cleared -> {
            if (observed == null) {
                listOf(Observed.Cleared(slot, generation))
            } else {
                listOf(Observed.Account(observed), Observed.Unsure)
            }
        }

        is ClearAnswer.Changed -> {
            listOf(Observed.Account(current), Observed.Unsure)
        }

        is ClearAnswer.Failed -> {
            listOf(Observed.Unsure)
        }
    }

/** What the answer showed, by the rule of [SaveAnswer.observed]. */
internal fun KeyAnswer.observed(): List<Observed> =
    when (this) {
        is KeyAnswer.Committed -> {
            if (observed == null) {
                listOf(Observed.Committed(revision, keyEpoch, generations))
            } else {
                listOf(Observed.Account(observed), Observed.Unsure)
            }
        }

        is KeyAnswer.Superseded -> {
            listOf(Observed.Account(current), Observed.Unsure)
        }

        is KeyAnswer.Failed -> {
            listOf(Observed.Unsure)
        }
    }
