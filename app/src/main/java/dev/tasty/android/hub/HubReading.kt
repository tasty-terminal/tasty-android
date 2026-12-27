package dev.tasty.android.hub

import androidx.annotation.WorkerThread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.tasty_account.AccountMode
import uniffi.tasty_account.DeviceRecord

// Judging an account

/** This record with every generation that [floor] knows to be newer. */
internal fun DeviceRecord.raisedBy(floor: Floor): DeviceRecord =
    copy(
        generations =
            generations.zip(floor.generations) { kept, seen ->
                val newer = seen?.toULong()
                if (kept == null || newer == null) kept ?: newer else maxOf(kept, newer)
            },
    )

/** What becomes of a list of an account. */
internal sealed interface Verdict {
    class Accepted(
        /** The record from now on; null when the account has no key state. */
        val kept: DeviceRecord?,
        /** The slots that are older than what this device has seen. Their generations stay in [kept]. */
        val older: Set<Int>,
    ) : Verdict

    data class Refused(
        val why: Refusal,
    ) : Verdict

    /** It makes no sense. */
    data object Unreadable : Verdict
}

/**
 * Judges [list] by the [record] of this device and the [floor] of the sign-in. A slot that is older
 * is left out and the rest is judged again, so that one old slot does not take the others with it.
 * [keyState] is the one of [list]; null when it has none.
 */
internal fun judged(
    record: DeviceRecord?,
    floor: Floor,
    list: AccountSeen,
    keyState: KeyStateRead.Parsed?,
    judge: (DeviceRecord?, List<Long?>) -> Judgement,
): Verdict {
    if (keyState != null && list.keyEpoch < floor.keyEpoch) return Verdict.Refused(Refusal.Stale)
    // Seen in this sign-in, though the record does not have it yet.
    if (keyState == null && floor.keyEpoch > 0) return Verdict.Refused(Refusal.Missing)
    val known = record?.raisedBy(floor)
    val older = HashSet<Int>()
    val generations = list.slots.map<SlotMark, Long?> { it.generation }.toMutableList()

    fun leaveOut(slot: Int) {
        older += slot
        generations[slot - 1] = null
    }
    if (record == null) {
        for (slot in 1..SLOT_COUNT) {
            val seen = floor.generations[slot - 1]
            if (seen != null && list.slots[slot - 1].generation < seen) leaveOut(slot)
        }
    }
    while (true) {
        when (val judgement = judge(known, generations)) {
            is Judgement.Accepted -> {
                return if (keyState == null && list.slots.any { !it.empty }) {
                    Verdict.Unreadable
                } else {
                    Verdict.Accepted(judgement.kept?.raisedBy(floor), older)
                }
            }

            is Judgement.SlotOlder -> {
                // One that is left out already cannot be older, so this ends after the three slots.
                if (judgement.slot in older) return Verdict.Unreadable
                leaveOut(judgement.slot)
            }

            is Judgement.Refused -> {
                return Verdict.Refused(judgement.why)
            }

            Judgement.Invalid -> {
                return Verdict.Unreadable
            }
        }
    }
}

/**
 * Whether the page says that the passphrase was changed on another device: the account was encrypted
 * when this device saw it last, and is now under a newer key that is not here. A device that
 * remembers it as plain had no key that could have changed.
 */
internal fun showsChanged(
    before: DeviceRecord?,
    now: KeyStateRead.Parsed?,
    hasKey: Boolean,
): Boolean =
    !hasKey &&
        now != null &&
        now.encrypted &&
        before != null &&
        before.mode == AccountMode.ENCRYPTED &&
        now.keyEpoch.toULong() > before.keyEpoch

/** Whether [got], read after [list], is what the list says about it. */
internal fun matches(
    list: AccountSeen,
    number: Int,
    got: SlotGot,
): Boolean {
    val mark = list.slots[number - 1]
    return got.seen == SlotSeen(number, mark.generation, list.keyEpoch, mark.empty) &&
        (got.payload == null) == mark.empty &&
        (got.payload?.size ?: 0).toLong() == mark.size
}

// The shape of a slot

/** Whether the content of a slot is there. */
internal enum class SlotLoad { Failed, Empty, Loaded }

/** What came out of the content of a slot. */
internal sealed interface Opening {
    data object NewerEnvelope : Opening

    /** The envelope is unknown or of the other mode. */
    data object Mismatch : Opening

    data object NotAuthentic : Opening

    data object NewerDocument : Opening

    data object BadDocument : Opening

    class Open(
        val head: DocumentHead,
    ) : Opening
}

/** How a slot is shown. The first that holds counts, and [open] is called only when it matters. */
internal inline fun slotShape(
    older: Boolean,
    load: SlotLoad,
    encrypted: Boolean,
    hasKey: Boolean,
    open: () -> Opening,
): SlotShape {
    if (older) return SlotShape(SlotLook.Older, EnvelopeState.Unknown)
    when (load) {
        SlotLoad.Failed -> return SlotShape(SlotLook.LoadFailed, EnvelopeState.Unknown)
        SlotLoad.Empty -> return SlotShape(SlotLook.Empty, EnvelopeState.Unknown)
        SlotLoad.Loaded -> Unit
    }
    val opening = open()
    val shape =
        when (opening) {
            Opening.NewerEnvelope -> return SlotShape(SlotLook.NewerFormat, EnvelopeState.NewerVersion)
            Opening.Mismatch -> return SlotShape(SlotLook.Damaged, EnvelopeState.Fails)
            Opening.NotAuthentic -> SlotShape(SlotLook.Damaged, EnvelopeState.Fails, byKey = encrypted)
            Opening.NewerDocument -> SlotShape(SlotLook.NewerFormat, EnvelopeState.Opens, byKey = encrypted)
            Opening.BadDocument -> SlotShape(SlotLook.Damaged, EnvelopeState.Opens, byKey = encrypted)
            is Opening.Open -> SlotShape(SlotLook.Open, EnvelopeState.Opens, opening.head, encrypted)
        }
    return if (encrypted && !hasKey) shape.relocked() else shape
}

// What could not be saved

/**
 * Whether the page says that something is only in memory because it could not be written. Closing that
 * hides it, until a write worked and a later one fails again.
 */
internal data class UnsavedMark(
    val failing: Boolean = false,
    val hidden: Boolean = false,
) {
    val shown: Boolean
        get() = failing && !hidden

    fun afterWrite(ok: Boolean): UnsavedMark = if (ok) UnsavedMark() else copy(failing = true)

    fun closed(): UnsavedMark = copy(hidden = failing)
}

/** What the pages say besides the [HubState]. */
internal data class HubNotes(
    /** The record of this device. */
    val record: UnsavedMark = UnsavedMark(),
    /** The data key of the slots. */
    val slotKey: UnsavedMark = UnsavedMark(),
    /** The passphrase was changed on another device ([showsChanged]). */
    val keysChanged: Boolean = false,
) {
    /** This once the data key in memory is gone. */
    fun withoutKey(): HubNotes = copy(slotKey = UnsavedMark())
}

// The data key in memory

/**
 * The data key in memory. It belongs to an account and not to a sign-in: it stays when the sign-in
 * expired, and still opens the slots when the same account signs in again.
 *
 * Its lock is held while a slot is being opened, so only [has] is for the main thread.
 */
internal class HeldKey {
    private class Held(
        val accountId: String,
        val fingerprint: ByteArray,
        val key: KeyHandle,
    ) {
        fun isFor(
            accountId: String,
            fingerprint: ByteArray,
        ) = this.accountId == accountId && this.fingerprint.contentEquals(fingerprint)
    }

    @Volatile private var held: Held? = null

    /** Whether it is the key of [accountId] under the key state with [fingerprint]. */
    fun has(
        accountId: String,
        fingerprint: ByteArray,
    ): Boolean = held?.isFor(accountId, fingerprint) == true

    /** Runs [block] with that key, or with null without it. The key stays open until [block] returns. */
    @WorkerThread
    fun <T> use(
        accountId: String,
        fingerprint: ByteArray,
        block: (KeyHandle?) -> T,
    ): T = synchronized(this) { block(held?.takeIf { it.isFor(accountId, fingerprint) }?.key) }

    /** Takes [key] over, which this closes from now on. */
    @WorkerThread
    fun put(
        accountId: String,
        fingerprint: ByteArray,
        key: KeyHandle,
    ) = synchronized(this) {
        drop()
        held = Held(accountId, fingerprint, key)
    }

    @WorkerThread
    fun drop() =
        synchronized(this) {
            held?.key?.close()
            held = null
        }
}

// Reading

/** The account as the page shows it after it was accepted. */
internal class AccountView(
    val snapshot: Snapshot,
    /** Slot 1 first. */
    val shapes: List<SlotShape>,
    /** Of the key state that a data key is needed for; null when none is. */
    val needsKeyOf: ByteArray?,
    /** Whether the slots cannot be opened, because the data key is not on this device. */
    val locked: Boolean,
) {
    /** This once the data key is gone. */
    fun relocked(): AccountView =
        if (needsKeyOf == null || locked) {
            this
        } else {
            AccountView(snapshot, shapes.map { it.relocked() }, needsKeyOf, locked = true)
        }
}

/** How reading an account ended. */
internal sealed interface ReadEnd {
    class Accepted(
        val view: AccountView,
    ) : ReadEnd

    data class Refused(
        val why: Refusal,
    ) : ReadEnd

    data class NotRead(
        val why: Unread,
    ) : ReadEnd

    /** The data key could not be read from the device. */
    data class SecretsClosed(
        val why: SecretsWhy,
    ) : ReadEnd

    /** The Keystore key is gone, and the stored sign-in and the data key with it. */
    data object SignInLost : ReadEnd
}

/** How trying a passphrase ended. */
internal sealed interface UnlockEnd {
    class Open(
        val view: AccountView,
    ) : UnlockEnd

    /** The passphrase was not tried: a key is here already, or none is needed. */
    data object NotNeeded : UnlockEnd

    data object Wrong : UnlockEnd

    data object NoMemory : UnlockEnd

    data object Failed : UnlockEnd
}

/**
 * Reads the account of [seat] and opens its slots. The functions with a [HubSeat.SeatJob] are whole
 * jobs of its line but for showing the result.
 */
internal class HubReader(
    val seat: HubSeat,
    private val kit: HubKit,
    private val key: HeldKey,
    private val notes: MutableStateFlow<HubNotes>,
) {
    private val vault = kit.vault
    private val envelope = kit.envelope

    /**
     * The list is judged and put in the record before any slot is read, so what it showed is kept
     * also when a slot cannot be read. When a slot is not what the list says, another device came in
     * between, and everything is read once more.
     */
    suspend fun HubSeat.SeatJob.readAccount(): ReadEnd =
        readOnce() ?: readOnce() ?: unsure(ReadEnd.NotRead(Unread.Unreadable))

    /** What was read is not used, so nothing that was made before it is sure any more. */
    private fun HubSeat.SeatJob.unsure(end: ReadEnd): ReadEnd {
        saw(listOf(Observed.Unsure))
        return end
    }

    /** Null when a slot is not what the list says. */
    private suspend fun HubSeat.SeatJob.readOnce(): ReadEnd? {
        val keyNumber = seat.keyNumber()
        val answer = ask { overview() }
        saw(answer.observed())
        val list =
            when (answer) {
                is Asked.Got -> answer.value
                is Asked.Failed -> return ReadEnd.NotRead(answer.why)
            }
        if (list.accountId != seat.accountId) return unsure(ReadEnd.NotRead(Unread.Unreadable))
        val taken =
            when (val step = files { take(list, keyNumber) }) {
                is Step.Taken -> step
                is Step.Unused -> return unsure(step.end)
                is Step.Stopped -> return step.end
            }

        val payloads = arrayOfNulls<ByteArray>(SLOT_COUNT)
        for (number in 1..SLOT_COUNT) {
            if (list.slots[number - 1].empty) continue
            val slot = ask { readSlot(number) }
            saw(slot.observed())
            when (slot) {
                is Asked.Got -> {
                    if (!matches(list, number, slot.value)) return null
                    payloads[number - 1] = slot.value.payload
                }

                is Asked.Failed -> {
                    if (!slot.why.onlyThisSlot()) return ReadEnd.NotRead(slot.why)
                }
            }
        }

        val slots = list.slots.mapIndexed { at, mark -> SlotState(mark.generation, mark.empty, at + 1 in taken.older) }
        val snapshot =
            Snapshot(list.accountId, list.revision, list.keyEpoch, list.keyState, slots, payloads.toList())
        val view = files { view(snapshot, taken.keyState) }
        hold(snapshot)
        return ReadEnd.Accepted(view)
    }

    private sealed interface Step {
        class Taken(
            val keyState: KeyStateRead.Parsed?,
            val older: Set<Int>,
        ) : Step

        /** The list is refused or makes no sense, and changed nothing on the device. */
        class Unused(
            val end: ReadEnd,
        ) : Step

        class Stopped(
            val end: ReadEnd,
        ) : Step
    }

    /** Judges [list], and brings the record and the data key of this device up to it. */
    @WorkerThread
    private fun take(
        list: AccountSeen,
        keyNumber: Long,
    ): Step {
        val keyState =
            when (val read = list.keyState?.let(envelope::keyState)) {
                null -> null
                is KeyStateRead.Parsed -> read
                KeyStateRead.Newer -> return Step.Unused(ReadEnd.Refused(Refusal.KeyNewer))
                KeyStateRead.Bad -> return Step.Unused(ReadEnd.Refused(Refusal.KeyBad))
            }
        val before = kit.record().accounts[list.accountId]?.seen
        val verdict =
            judged(before, seat.floor(), list, keyState) { record, generations ->
                envelope.judge(record, keyState, generations)
            }
        val accepted =
            when (verdict) {
                is Verdict.Accepted -> verdict
                is Verdict.Refused -> return Step.Unused(ReadEnd.Refused(verdict.why))
                Verdict.Unreadable -> return Step.Unused(ReadEnd.NotRead(Unread.Unreadable))
            }

        val encrypted = keyState?.encrypted == true
        // Before the record: that one says next time that the passphrase was off already. A key that
        // stays is deleted by the next reading, and opens nothing until then. After a sign-out or another
        // sign-in the key in memory may belong to that one.
        if (!encrypted) {
            seat.putKey(keyNumber) {
                key.drop()
                vault.deleteSlotKey(seat.vaultSeat)
            }
        }
        // Another sign-in may have read a newer state meanwhile, which this list was not judged by.
        if (!remember(list.accountId, accepted.kept) { it == before }) {
            return Step.Unused(ReadEnd.NotRead(Unread.Unreadable))
        }
        val found = if (encrypted) findKey(keyState, keyNumber) else null
        val hasKey = found == Found.Here
        notes.update {
            val changed = encrypted && !hasKey && (it.keysChanged || showsChanged(before, keyState, hasKey = false))
            // Whoever deleted the key meanwhile has changed the mark too.
            val keepsMark = hasKey || seat.keyDroppedSince(keyNumber)
            (if (keepsMark) it else it.withoutKey()).copy(keysChanged = changed)
        }
        return when (found) {
            null, Found.Here, Found.Missing -> Step.Taken(keyState, accepted.older)
            is Found.Closed -> Step.Stopped(ReadEnd.SecretsClosed(found.why))
            Found.SignInLost -> Step.Stopped(ReadEnd.SignInLost)
        }
    }

    /**
     * Puts [kept] in the record if [replaces] is true for what the record has of the account by then,
     * and returns whether it was. Also writes again what could not be written the last time.
     */
    @WorkerThread
    private fun remember(
        accountId: String,
        kept: DeviceRecord?,
        replaces: (DeviceRecord?) -> Boolean,
    ): Boolean {
        var fits = false
        val written =
            kit.updateRecord { record ->
                val account = record.accounts[accountId] ?: HubAccountRecord()
                // Under the lock of the record, so nothing comes between this and the change.
                fits = replaces(account.seen)
                if (!fits || account.seen == kept) {
                    record
                } else {
                    record.copy(accounts = record.accounts + (accountId to account.copy(seen = kept)))
                }
            }
        notes.update { it.copy(record = it.record.afterWrite(written)) }
        return fits
    }

    private sealed interface Found {
        data object Here : Found

        data object Missing : Found

        data class Closed(
            val why: SecretsWhy,
        ) : Found

        data object SignInLost : Found
    }

    /** Has the data key of [keyState] in memory, if this device has it. */
    @WorkerThread
    private fun findKey(
        keyState: KeyStateRead.Parsed,
        keyNumber: Long,
    ): Found {
        if (key.has(seat.accountId, keyState.fingerprint)) {
            if (notes.value.slotKey.failing) save(keyState.fingerprint, keyNumber)
            return if (key.has(seat.accountId, keyState.fingerprint)) Found.Here else Found.Missing
        }
        // Not the one of a newer sign-in.
        seat.putKey(keyNumber) { key.drop() }
        return when (val read = vault.readSlotKey(seat.vaultSeat)) {
            is VaultRead.Found -> read.value.use { restore(it, keyState, keyNumber) }
            VaultRead.Missing -> Found.Missing
            VaultRead.KeyLost -> Found.SignInLost
            VaultRead.Locked -> Found.Closed(SecretsWhy.Store)
            VaultRead.Failed -> Found.Closed(SecretsWhy.Unread)
        }
    }

    @WorkerThread
    private fun restore(
        stored: StoredSlotKey,
        keyState: KeyStateRead.Parsed,
        keyNumber: Long,
    ): Found {
        val fits = stored.isFor(seat.accountId, keyState.fingerprint)
        val handle = if (fits) envelope.dataKey(stored.key) else null
        if (handle == null) {
            vault.deleteSlotKey(seat.vaultSeat)
            return Found.Missing
        }
        val put = seat.putKey(keyNumber) { key.put(seat.accountId, keyState.fingerprint, handle) }
        if (put == null) handle.close()
        return if (put == null) Found.Missing else Found.Here
    }

    /** Writes the key in memory to the device, unless it was deleted since [keyNumber]. */
    @WorkerThread
    private fun save(
        fingerprint: ByteArray,
        keyNumber: Long,
    ) {
        seat.putKey(keyNumber) {
            val saved = write(fingerprint)
            // In the same block, so that it does not bring back a mark that went with the key.
            notes.update { it.copy(slotKey = it.slotKey.afterWrite(saved)) }
        }
    }

    @WorkerThread
    private fun write(fingerprint: ByteArray): Boolean {
        val bytes = key.use(seat.accountId, fingerprint) { it?.export() } ?: return false
        try {
            return vault.saveSlotKey(seat.vaultSeat, fingerprint, bytes)
        } finally {
            bytes.fill(0)
        }
    }

    /** Opens the slots of [snapshot] with the key that is in memory now. It asks no Hub. */
    @WorkerThread
    private fun view(
        snapshot: Snapshot,
        keyState: KeyStateRead.Parsed?,
    ): AccountView {
        val fingerprint = keyState?.takeIf { it.encrypted }?.fingerprint
        if (fingerprint == null) return AccountView(snapshot, shapes(snapshot, false, null), null, locked = false)
        return key.use(seat.accountId, fingerprint) { held ->
            AccountView(snapshot, shapes(snapshot, true, held), fingerprint, locked = held == null)
        }
    }

    private fun shapes(
        snapshot: Snapshot,
        encrypted: Boolean,
        held: KeyHandle?,
    ): List<SlotShape> =
        (1..SLOT_COUNT).map { number ->
            val slot = snapshot.slot(number)
            val payload = snapshot.payload(number)
            val load =
                when {
                    slot.empty -> SlotLoad.Empty
                    payload == null -> SlotLoad.Failed
                    else -> SlotLoad.Loaded
                }
            slotShape(slot.older, load, encrypted, hasKey = held != null) {
                val seen = SlotSeen(number, slot.generation, snapshot.keyEpoch, slot.empty)
                opening(envelope.open(snapshot.accountId, seen, encrypted, held, checkNotNull(payload)))
            }
        }

    /** Takes only the head out of the document, which is not kept. */
    private fun opening(unsealed: Unsealed): Opening =
        when (unsealed) {
            Unsealed.NewerVersion -> {
                Opening.NewerEnvelope
            }

            Unsealed.Mismatch -> {
                Opening.Mismatch
            }

            Unsealed.NotAuthentic -> {
                Opening.NotAuthentic
            }

            is Unsealed.Document -> {
                try {
                    when (val read = envelope.head(unsealed.bytes)) {
                        is HeadRead.Good -> Opening.Open(read.head)
                        HeadRead.Newer -> Opening.NewerDocument
                        HeadRead.Bad -> Opening.BadDocument
                    }
                } finally {
                    unsealed.bytes.fill(0)
                }
            }
        }

    /**
     * Unlocks the data key of [now] with [passphrase], keeps it, and opens the slots that were read
     * already. A key that cannot be written still opens them, until the app ends. [keyNumber] is from
     * when the user handed the passphrase over; after a sign-out since then nothing is computed.
     */
    suspend fun HubSeat.SeatJob.unlockSlots(
        now: AccountView,
        passphrase: ByteArray,
        keyNumber: Long,
    ): UnlockEnd {
        val fingerprint = now.needsKeyOf
        val state = now.snapshot.keyState
        if (fingerprint == null || state == null) return UnlockEnd.NotNeeded
        // The computation of a seat that was closed goes on, and two would need twice the memory. The
        // block returns only after it.
        val end =
            computing.withLock {
                files {
                    if (key.has(seat.accountId, fingerprint)) {
                        UnlockEnd.NotNeeded
                    } else if (seat.keyDroppedSince(keyNumber)) {
                        UnlockEnd.Failed
                    } else {
                        when (val unlocked = envelope.unlock(state, seat.accountId, passphrase)) {
                            is Unlocked.Key -> keep(unlocked.key, fingerprint, keyNumber)
                            Unlocked.Wrong -> UnlockEnd.Wrong
                            Unlocked.NoMemory -> UnlockEnd.NoMemory
                            Unlocked.Failed -> UnlockEnd.Failed
                        }
                    }
                }
            }
        return end ?: UnlockEnd.Open(files { view(now.snapshot, envelope.keyState(state) as? KeyStateRead.Parsed) })
    }

    /** Null when [handle] is kept, and [UnlockEnd.Failed] when a sign-out came first. */
    @WorkerThread
    private fun keep(
        handle: KeyHandle,
        fingerprint: ByteArray,
        keyNumber: Long,
    ): UnlockEnd? {
        val kept =
            seat.putKey(keyNumber) {
                key.put(seat.accountId, fingerprint, handle)
                val saved = write(fingerprint)
                // In the same block, so that it does not bring back a mark that went with the key.
                notes.update { it.copy(slotKey = it.slotKey.afterWrite(saved), keysChanged = false) }
            }
        if (kept == null) {
            handle.close()
            return UnlockEnd.Failed
        }
        return null
    }

    /**
     * Forgets what this device has seen of the account, and the data key first: with the key still
     * there nothing changes, and this is false. Also after a sign-out or another sign-in, whose
     * record this is by then. When it is true the account is to be read again.
     */
    suspend fun HubSeat.SeatJob.forgetAccount(): Boolean =
        files {
            // All in one block, so that no sign-out and no other sign-in comes in between.
            seat.dropKey {
                val before = kit.record().accounts[seat.accountId]?.seen
                val gone =
                    !seat.closed && vault.owns(seat.vaultSeat) && vault.deleteSlotKey(seat.vaultSeat)
                if (gone) {
                    key.drop()
                    notes.update { it.withoutKey() }
                }
                val forgotten = gone && remember(seat.accountId, null) { it == before }
                if (forgotten) seat.forgetFloor()
                forgotten
            }
        }

    private companion object {
        /** Held while the native library computes a key from a passphrase. One for the process. */
        val computing = Mutex()
    }
}

/** Whether a slot that failed for this is only not loaded, instead of ending the whole reading. */
internal fun Unread.onlyThisSlot(): Boolean =
    when (this) {
        Unread.Offline,
        Unread.Busy,
        -> true

        Unread.Expired,
        Unread.Store,
        Unread.Unreadable,
        -> false
    }
