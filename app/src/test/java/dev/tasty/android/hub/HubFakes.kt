package dev.tasty.android.hub

import dev.tasty.android.net.KeyVaultException
import dev.tasty.android.net.KeyVaultException.Kind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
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

/** The wrapped files in memory, with the failures a test asks for. */
internal class Secrets : HubSecrets {
    val files = LinkedHashMap<String, ByteArray>()
    val loadFails = HashMap<String, Exception>()
    val replaceFails = HashMap<String, Exception>()
    val deleteFails = HashSet<String>()
    var aliasFails = false

    /** Every change that happened, in order. */
    val changes = ArrayList<String>()

    /** What was handed over in either direction, to see that it was cleared. */
    val handed = ArrayList<ByteArray>()

    override fun load(name: String): ByteArray? {
        loadFails[name]?.let { throw it }
        return files[name]?.copyOf()?.also { handed += it }
    }

    override fun replace(
        name: String,
        secret: ByteArray,
    ) {
        handed += secret
        replaceFails[name]?.let { throw it }
        files[name] = secret.copyOf()
        changes += "write $name"
    }

    override fun delete(name: String) {
        if (name in deleteFails) throw failure(Kind.Storage)
        if (files.remove(name) != null) changes += "delete $name"
    }

    override fun deleteKeystoreKey() {
        if (aliasFails) throw failure(Kind.Keystore)
        changes += "delete alias"
    }
}

internal fun failure(kind: Kind) = KeyVaultException(kind, "asked for by the test, conspicuous")

internal const val ACCOUNT_A = "11111111-2222-4333-8444-555555555555"
internal const val ACCOUNT_B = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
internal val FINGERPRINT = ByteArray(32) { (it + 1).toByte() }
internal val DATA_KEY = ByteArray(32) { (it + 101).toByte() }

/**
 * A door whose sign-ins the browser approves with the address [APPROVED]. It stores into [vault] like
 * the real one, and writes down what the Hub would be asked.
 */
internal class FakeDoor(
    private val vault: HubVault,
) : HubDoor {
    class Grant : GrantHandle {
        var closed = false

        override fun close() {
            closed = true
        }
    }

    class Tokens(
        val accountId: String,
    ) : TokensHandle {
        var closed = false

        override fun close() {
            closed = true
        }
    }

    /** An attempt that takes one answer, like the real one. */
    inner class Login(
        override val url: String,
    ) : LoginHandle {
        var over = false
        var closed = false

        override fun ended() = over

        override fun check(uri: String): CallbackCheck {
            if (uri !in listOf(APPROVED, DECLINED, BROKEN)) return CallbackCheck.Ignored
            if (over) return CallbackCheck.Ended
            over = true
            if (uri != APPROVED) return CallbackCheck.Refused(uri == DECLINED)
            return CallbackCheck.Approved(Grant().also { grants += it })
        }

        override fun close() {
            closed = true
        }
    }

    val logins = ArrayList<Login>()
    val grants = ArrayList<Grant>()
    val tokens = ArrayList<Tokens>()
    val sentNames = ArrayList<String?>()
    var exchanges = 0
    var revokes = 0
    var closedSessions = 0

    /** How often a stored sign-in went on, and how often the Hub was asked to end one. */
    var restored = 0
    var signOuts = 0

    /** The account that approves in the browser. */
    var approves = ACCOUNT_A
    var exchangeFails: ExchangeFailure? = null
    var cannotStart = false
    var refusesStored = false

    /** Whether the Hub confirms that it ended a sign-in. */
    var tellsHub = true

    /** Runs in the exchange, before its answer, and while the tokens are being stored. */
    var duringExchange: () -> Unit = {}
    var duringStart: () -> Unit = {}

    /** Runs while the Hub is asked to end a sign-in. */
    var duringSignOut: () -> Unit = {}

    override fun startLogin(): LoginHandle? =
        if (cannotStart) null else Login("https://hub.test/${logins.size + 1}").also { logins += it }

    override fun exchange(
        grant: GrantHandle,
        deviceName: String?,
    ): Exchanged {
        exchanges += 1
        sentNames += deviceName
        duringExchange()
        exchangeFails?.let { return Exchanged.Failed(it) }
        return Exchanged.Got(Tokens(approves).also { tokens += it }, approves)
    }

    override fun start(
        tokens: TokensHandle,
        vaultSeat: Long,
    ): Started {
        duringStart()
        val stored = vault.saveLogin(vaultSeat, (tokens as Tokens).accountId, "new-token".toByteArray())
        return if (stored == LoginStore.Stored) Started.Open(session()) else Started.NotStored(stored)
    }

    override fun restore(
        login: StoredLogin,
        vaultSeat: Long,
    ): OpenSession? = if (refusesStored) null else session().also { restored += 1 }

    override fun revoke(tokens: TokensHandle) {
        check(!(tokens as Tokens).closed) { "the tokens are gone" }
        revokes += 1
    }

    private fun session() = OpenSession(FakePort(), ::signOut) { closedSessions += 1 }

    private fun signOut(): Boolean {
        signOuts += 1
        duringSignOut()
        return tellsHub
    }

    companion object {
        const val APPROVED = "app:/approved"
        const val DECLINED = "app:/declined"
        const val BROKEN = "app:/broken"
    }
}

/** A [HubAccount] over [secrets] and everything around it, with each step held until [settle]. */
internal class AccountDevice(
    val secrets: Secrets = Secrets(),
    first: (AccountDevice) -> HubState = { HubState.Opening },
) {
    val line = Steps()
    val io = Steps()
    val main = Steps()
    val scope = CoroutineScope(SupervisorJob() + line)
    val vault = HubVault(secrets) {}
    val door = FakeDoor(vault)
    val kit = HubKit(door, vault, { record }, ::deleteRecord) { "phone" }
    var record = HubRecordState.New

    /** Whether the damaged record cannot be deleted. */
    var recordStays = false

    /** Completing it ends the time a sign-out waits for the Hub. */
    val signOutWait = CompletableDeferred<Unit>()
    var connects = true
    var hasBrowser = true
    var time = 0L

    /** The addresses the browser was opened with. */
    val opened = ArrayList<String>()

    val account: HubAccount

    init {
        val state = first(this)
        account =
            HubAccount(
                connect = { kit.takeIf { connects } },
                browser = { url -> hasBrowser.also { if (it) opened += url } },
                now = { time },
                ticks = emptyFlow(),
                signOutWait = { signOutWait.await() },
                scope = scope,
                io = io,
                main = main,
                first = state,
                kit = kit.takeIf { state != HubState.Opening },
            )
    }

    val state: HubState
        get() = account.state.value

    private fun deleteRecord(): Boolean {
        check(record == HubRecordState.Bad) { "only a damaged record is deleted" }
        if (recordStays) return false
        record = HubRecordState.New
        secrets.changes += "delete record"
        return true
    }

    /** Runs everything that waits, and what follows from it. */
    fun settle() {
        while (line.waiting + io.waiting + main.waiting > 0) {
            line.run()
            io.run()
            main.run()
        }
    }

    fun open(): AccountDevice {
        account.open()
        settle()
        return this
    }

    fun end() {
        scope.cancel()
        settle()
    }

    /**
     * The page of [accountId], whose sign-in expired and whose data key is still there. The seat
     * signed in itself, or with [atStart] it read the sign-in that was stored before. With
     * [loginGone] the sign-in was deleted when it expired; without it that deletion failed, and the
     * file is still there.
     */
    fun expired(
        accountId: String = ACCOUNT_A,
        atStart: Boolean = false,
        loginGone: Boolean = false,
    ): HubState.Expired {
        val number = vault.newSeat()
        if (atStart) {
            secrets.files[HubVault.LOGIN] = HubSecretLayout.login(accountId, "old-token".toByteArray())
            (vault.readLogin(number) as VaultRead.Found).value.close()
        } else {
            check(vault.saveLogin(number, accountId, "old-token".toByteArray()) == LoginStore.Stored)
        }
        check(vault.saveSlotKey(number, FINGERPRINT, DATA_KEY))
        if (loginGone) {
            check(vault.clearLogin(number))
        } else {
            secrets.deleteFails += HubVault.LOGIN
            check(!vault.clearLogin(number))
            secrets.deleteFails -= HubVault.LOGIN
        }
        vault.close(number)
        return HubState.Expired(HubSeat(accountId, number, FakePort(), scope, io, main))
    }

    fun signIn(confirming: Confirming? = null) = account.signIn(WINDOW, confirming)

    fun callback(
        text: String = FakeDoor.APPROVED,
        alone: Boolean = false,
    ) = account.callback(text, alone)

    /** The refresh token on the device; null without a sign-in. */
    fun storedToken(): String? =
        secrets.files[HubVault.LOGIN]?.let { content ->
            checkNotNull(HubSecretLayout.login(content)).use { String(it.refreshToken) }
        }

    companion object {
        const val WINDOW = 7
    }
}
