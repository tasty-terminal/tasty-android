package dev.tasty.android.hub

import java.util.concurrent.atomic.AtomicInteger

/** How many slots an account has. They are numbered from 1. */
internal const val SLOT_COUNT = 3

/**
 * The key state of an account as the Hub sent it. Two are the same when their text is: one whose
 * fields only changed their order counts as another, which costs a read and never a wrong write.
 * It holds the wrapped data key, so [toString] leaves the text out.
 */
internal data class KeyStateSeen(
    val json: String,
) {
    override fun toString(): String = "KeyStateSeen"
}

/** One slot as an answer showed it. */
internal data class SlotSeen(
    val number: Int,
    val generation: Long,
    val keyEpoch: Long,
    val empty: Boolean,
) {
    init {
        require(number in 1..SLOT_COUNT) { "there is no slot $number" }
    }
}

/** What the list of an account says about one slot. */
internal data class SlotMark(
    val generation: Long,
    val empty: Boolean,
    /** The bytes of its content. */
    val size: Long,
)

/** One slot with its content, which is null when it is empty. */
internal class SlotGot(
    val seen: SlotSeen,
    val payload: ByteArray?,
) {
    override fun toString(): String = "SlotGot($seen, ${payload?.size ?: 0} bytes)"
}

/** A whole account as an answer showed it. The account id is the user's, so [toString] leaves it out. */
internal data class AccountSeen(
    val accountId: String,
    val revision: Long,
    val keyEpoch: Long,
    /** Null when the account has none yet. */
    val keyState: KeyStateSeen?,
    /** Slot 1 first. */
    val slots: List<SlotMark>,
) {
    init {
        require(slots.size == SLOT_COUNT) { "an account has $SLOT_COUNT slots" }
    }

    override fun toString(): String = "AccountSeen(revision=$revision, keyEpoch=$keyEpoch, slots=$slots)"
}

/** One thing an answer of the Hub showed about the account. */
internal sealed interface Observed {
    data class Account(
        val account: AccountSeen,
    ) : Observed

    data class Slot(
        val slot: SlotSeen,
    ) : Observed

    /** The Hub confirmed this save itself. */
    data class Saved(
        val slot: Int,
        val generation: Long,
    ) : Observed

    /** The Hub confirmed itself that this slot was emptied. */
    data class Cleared(
        val slot: Int,
        val generation: Long,
    ) : Observed

    /** The Hub confirmed this change of the key state itself. */
    data class Committed(
        val revision: Long,
        val keyEpoch: Long,
        /** Of every slot, slot 1 first. */
        val generations: List<Long>,
    ) : Observed

    /** Something may have been seen that the answer does not tell. */
    data object Unsure : Observed

    /** No state of the account was seen. */
    data object Nothing : Observed
}

/** The parts of a [Snapshot] that can turn out to be out of date, each on its own. */
internal enum class StaleMark {
    KeyState,
    Slot1,
    Slot2,
    Slot3,
    ;

    companion object {
        val All: Set<StaleMark> = entries.toSet()

        fun forSlot(number: Int): StaleMark =
            when (number) {
                1 -> Slot1
                2 -> Slot2
                3 -> Slot3
                else -> throw IllegalArgumentException("there is no slot $number")
            }
    }
}

/** One slot of a [Snapshot]. */
internal data class SlotState(
    val generation: Long,
    val empty: Boolean,
    /** Whether the Hub gave an older version of it than this device has seen. */
    val older: Boolean = false,
)

/**
 * One accepted reading of an account. A form or a question keeps the one it was opened with.
 *
 * It never changes, except that parts of it can be marked as stale once another state was seen. A
 * mark stays: when a later answer looks like this snapshot again, what was made from it is still not
 * sent. Only a new reading, which is a new snapshot, starts without marks.
 */
internal class Snapshot(
    val accountId: String,
    val revision: Long,
    val keyEpoch: Long,
    /** Null when the account has none yet. */
    val keyState: KeyStateSeen?,
    /** Slot 1 first. */
    val slots: List<SlotState>,
    /** The content of each slot as the Hub gave it; null for a slot that is empty or was not loaded. */
    private val payloads: List<ByteArray?> = List(SLOT_COUNT) { null },
) {
    init {
        require(slots.size == SLOT_COUNT) { "an account has $SLOT_COUNT slots" }
        require(payloads.size == SLOT_COUNT) { "an account has $SLOT_COUNT slots" }
    }

    /** A bit for each [StaleMark]. */
    private val stale = AtomicInteger()

    fun slot(number: Int): SlotState = slots[number - 1]

    fun payload(number: Int): ByteArray? = payloads[number - 1]

    fun isStale(mark: StaleMark): Boolean = stale.get() and mark.bit != 0

    fun anyStale(marks: Set<StaleMark>): Boolean = marks.any(::isStale)

    /** Only for the [HubSeat] this snapshot belongs to. */
    internal fun mark(marks: Set<StaleMark>) {
        val bits = marks.fold(0) { all, mark -> all or mark.bit }
        stale.updateAndGet { it or bits }
    }

    override fun toString(): String = "Snapshot(revision=$revision, keyEpoch=$keyEpoch, slots=$slots)"

    private val StaleMark.bit: Int
        get() = 1 shl ordinal
}

/** Why the account could not be read, or why a write failed ([WriteFailure]). */
internal enum class Unread {
    /** The Hub no longer takes the sign-in. */
    Expired,

    /** The device could not store or read the sign-in. */
    Store,

    /** The Hub was not reached. */
    Offline,

    /** The Hub asks to wait. */
    Busy,

    /** The Hub failed or refused the request, or its answer makes no sense. */
    Unreadable,
}

/** Why an account that was read is not used. */
internal enum class Refusal {
    /** This device has seen a key state, and now there is none. */
    Missing,

    /** A newer version of the app wrote the key state. */
    KeyNewer,

    /** The key state cannot be understood. */
    KeyBad,

    /** It is older than what this device has seen. */
    Stale,

    /** It says that the slots are not encrypted, under the same key epoch that said they are. */
    PlainClaim,
}

/** What reading the account came to. */
internal sealed interface Reading {
    data class NotRead(
        val why: Unread,
    ) : Reading

    data class Refused(
        val why: Refusal,
    ) : Reading

    data class Accepted(
        val snapshot: Snapshot,
    ) : Reading
}

/** What the page shows a slot as. */
internal enum class SlotLook {
    /** The Hub gave an older version of it than this device has seen. */
    Older,

    /** It has something, which could not be loaded. */
    LoadFailed,
    Empty,

    /** A newer version of the app saved it. */
    NewerFormat,
    Damaged,

    /** It is encrypted, and this device has no key for it. */
    Locked,
    Open,
}

/** Whether the content of a slot comes out of its envelope, whatever the document in it is. */
internal enum class EnvelopeState {
    Opens,
    Fails,
    NewerVersion,

    /** There is none, or it was not tried with a key. */
    Unknown,
}

/** The head of a document in a slot. Its names are the user's, so [toString] leaves them out. */
internal class DocumentHead(
    /** RFC 3339, UTC. */
    val createdAt: String,
    val deviceName: String?,
    val slotName: String?,
) {
    override fun toString(): String = "DocumentHead"
}

/** One slot as the page shows it. */
internal data class SlotShape(
    val look: SlotLook,
    val envelope: EnvelopeState,
    /** Null unless it is [SlotLook.Open]. */
    val head: DocumentHead? = null,
    /** Whether only the data key showed this. */
    val byKey: Boolean = false,
) {
    /** This once the data key is gone. */
    fun relocked(): SlotShape = if (byKey) SlotShape(SlotLook.Locked, EnvelopeState.Unknown) else this
}
