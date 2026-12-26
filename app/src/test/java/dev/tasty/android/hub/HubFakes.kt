package dev.tasty.android.hub

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext

/** Work that waits until the test runs it, on the thread of the test. Not running it holds it. */
internal class Steps : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()

    val waiting: Int
        get() = queue.size

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = queue.addLast(block)

    fun runOne() = queue.removeFirst().run()

    fun run() {
        while (waiting > 0) runOne()
    }
}

internal data class FakeSave(
    val name: String,
) : SaveHandle

internal data class FakeKeyRequest(
    val name: String,
) : KeyRequestHandle

/** A Hub that gives the answers the test put in line, and writes down what it was asked. */
internal class FakePort : HubPort {
    val calls = ArrayList<String>()

    val overviews = ArrayDeque<Asked<AccountSeen>>()
    val reads = ArrayDeque<Asked<SlotSeen>>()
    val saves = ArrayDeque<SaveAnswer>()
    val clears = ArrayDeque<ClearAnswer>()
    val keys = ArrayDeque<KeyAnswer>()

    /** Runs inside each call, before it returns. */
    var during: () -> Unit = {}

    private fun <T> answer(
        call: String,
        answers: ArrayDeque<T>,
    ): T {
        calls += call
        during()
        return answers.removeFirstOrNull() ?: error("no answer for $call")
    }

    override fun overview() = answer("overview", overviews)

    override fun readSlot(slot: Int) = answer("readSlot $slot", reads)

    override fun saveSlot(save: SaveHandle) = answer("saveSlot ${(save as FakeSave).name}", saves)

    override fun clearSlot(
        slot: Int,
        expectedGeneration: Long,
    ) = answer("clearSlot $slot @$expectedGeneration", clears)

    override fun replaceKeyState(request: KeyRequestHandle) =
        answer("replaceKeyState ${(request as FakeKeyRequest).name}", keys)
}

internal val KEY_STATE = KeyStateSeen("""{"mode":"plain"}""")
internal val OTHER_KEY_STATE = KeyStateSeen("""{"mode":"passphrase"}""")

/** An account whose slots 1 and 2 have something and whose slot 3 is empty. */
internal fun account(
    keyEpoch: Long = 1,
    keyState: KeyStateSeen? = KEY_STATE,
    generations: List<Long> = listOf(4, 5, 0),
    empty: List<Boolean> = listOf(false, false, true),
    revision: Long = 10,
) = AccountSeen("account", revision, keyEpoch, keyState, generations.zip(empty, ::SlotMark))

/** The accepted reading of [account]. */
internal fun snapshot(
    account: AccountSeen = account(),
    older: Set<Int> = emptySet(),
) = Snapshot(
    account.accountId,
    account.revision,
    account.keyEpoch,
    account.keyState,
    account.slots.mapIndexed { index, slot -> SlotState(slot.generation, slot.empty, index + 1 in older) },
)

internal fun slotSeen(
    number: Int = 1,
    generation: Long = 4,
    keyEpoch: Long = 1,
    empty: Boolean = false,
) = SlotSeen(number, generation, keyEpoch, empty)
