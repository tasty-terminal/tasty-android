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
import uniffi.tasty_account.AccountMode
import uniffi.tasty_account.DeviceRecord
import java.security.MessageDigest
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
    val reads = ArrayDeque<Asked<SlotGot>>()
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
    sizes: List<Long> = empty.map { if (it) 0 else 3 },
    accountId: String = "account",
) = AccountSeen(
    accountId,
    revision,
    keyEpoch,
    keyState,
    generations.indices.map { SlotMark(generations[it], empty[it], sizes[it]) },
)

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

internal fun slotGot(
    seen: SlotSeen = slotSeen(),
    payload: ByteArray? = if (seen.empty) null else ByteArray(3),
) = SlotGot(seen, payload)

internal fun plainKeys(epoch: Long = 1) = KeyStateSeen("plain $epoch")

/** A key state whose data key [passphrase] unlocks. */
internal fun encryptedKeys(
    epoch: Long = 2,
    passphrase: String = "first",
) = KeyStateSeen("encrypted $epoch $passphrase")

private fun sha256(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())

internal fun fingerprintOf(keys: KeyStateSeen): ByteArray = sha256("fingerprint of ${keys.json}")

internal fun dataKeyOf(keys: KeyStateSeen): ByteArray = sha256("key of ${keys.json}")

/** What is in a slot under [keys]: a document with [name]. */
internal fun sealed(
    keys: KeyStateSeen,
    name: String = "work",
): String = if (keys.json.startsWith("plain")) "plain|doc $name" else "sealed|${keys.json}|doc $name"

/**
 * The rules of the native library, on texts that are easy to write: a key state is one of
 * [plainKeys], [encryptedKeys], "newer" and "bad", and the content of a slot one of [sealed], or
 * begins with "newer". A document begins with "doc", or with "newer".
 */
internal class FakeEnvelope : HubEnvelope {
    class Key(
        val bytes: ByteArray,
    ) : KeyHandle {
        var closed = false

        override fun export(): ByteArray {
            check(!closed) { "the key is closed" }
            return bytes.copyOf()
        }

        override fun close() {
            closed = true
        }
    }

    /** Every key that was handed out. */
    val keys = ArrayList<Key>()

    /** How often a key was computed from a passphrase, and the most at the same time. */
    var unlocks = 0
    var most = 0
    private var running = 0

    /** Runs inside each computation. */
    var duringUnlock: () -> Unit = {}
    var noMemory = false

    /** The passphrases as they were handed over. */
    val typed = ArrayList<ByteArray>()

    /** The slots that were tried. */
    val opened = ArrayList<Int>()

    /** Runs before each slot is opened. */
    var duringOpen: () -> Unit = {}

    override fun keyState(seen: KeyStateSeen): KeyStateRead {
        val words = seen.json.split(' ')
        val mode =
            when (words[0]) {
                "plain" -> AccountMode.PLAIN
                "encrypted" -> AccountMode.ENCRYPTED
                "newer" -> return KeyStateRead.Newer
                else -> return KeyStateRead.Bad
            }
        return KeyStateRead.Parsed(mode, words[1].toLong(), fingerprintOf(seen))
    }

    /** Runs inside each judgement, after the record was read for it. */
    var duringJudge: () -> Unit = {}

    override fun judge(
        record: DeviceRecord?,
        keyState: KeyStateRead.Parsed?,
        generations: List<Long?>,
    ): Judgement {
        duringJudge()
        if (keyState == null) {
            return if (record == null) Judgement.Accepted(null) else Judgement.Refused(Refusal.Missing)
        }
        val epoch = keyState.keyEpoch.toULong()
        val seen = generations.map { it?.toULong() }
        if (record != null) {
            if (epoch < record.keyEpoch) return Judgement.Refused(Refusal.Stale)
            if (record.mode == AccountMode.ENCRYPTED && !keyState.encrypted && epoch == record.keyEpoch) {
                return Judgement.Refused(Refusal.PlainClaim)
            }
            for (at in seen.indices) {
                val known = record.generations[at]
                val now = seen[at]
                if (known != null && now != null && now < known) return Judgement.SlotOlder(at + 1)
            }
        }
        val kept = seen.mapIndexed { at, now -> now ?: record?.generations?.get(at) }
        return Judgement.Accepted(DeviceRecord(keyState.mode, epoch, kept))
    }

    override fun dataKey(bytes: ByteArray): KeyHandle? =
        if (bytes.size == 32) Key(bytes.copyOf()).also { keys += it } else null

    override fun unlock(
        keyState: KeyStateSeen,
        accountId: String,
        passphrase: ByteArray,
    ): Unlocked {
        unlocks += 1
        running += 1
        most = maxOf(most, running)
        typed += passphrase
        val text = String(passphrase)
        duringUnlock()
        running -= 1
        return when {
            noMemory -> Unlocked.NoMemory
            text != keyState.json.split(' ')[2] -> Unlocked.Wrong
            else -> Unlocked.Key(Key(dataKeyOf(keyState)).also { keys += it })
        }
    }

    override fun open(
        accountId: String,
        seen: SlotSeen,
        encrypted: Boolean,
        key: KeyHandle?,
        payload: ByteArray,
    ): Unsealed {
        duringOpen()
        opened += seen.number
        val parts = String(payload).split('|')
        val document = { Unsealed.Document(parts.last().toByteArray()) }
        return when (parts[0]) {
            "newer" -> {
                Unsealed.NewerVersion
            }

            "plain" -> {
                if (encrypted) Unsealed.Mismatch else document()
            }

            "sealed" -> {
                val right = key?.export().contentEquals(dataKeyOf(KeyStateSeen(parts[1])))
                if (!encrypted) {
                    Unsealed.Mismatch
                } else if (right) {
                    document()
                } else {
                    Unsealed.NotAuthentic
                }
            }

            else -> {
                Unsealed.Mismatch
            }
        }
    }

    override fun head(document: ByteArray): HeadRead {
        val text = String(document)
        return when {
            text.startsWith("doc ") -> HeadRead.Good(DocumentHead("2026-12-23T09:30:00Z", "phone", text.drop(4)))
            text.startsWith("newer") -> HeadRead.Newer
            else -> HeadRead.Bad
        }
    }
}

/**
 * What a Hub has. [answer] puts one whole reading of it in line; the test changes it like another
 * device would.
 */
internal data class OnHub(
    val keys: KeyStateSeen?,
    val contents: List<String?> = List(2) { keys?.let(::sealed) } + null,
    val generations: List<Long> = listOf(4, 5, 0),
    val revision: Long = 10,
    val accountId: String = ACCOUNT_A,
) {
    val epoch: Long
        get() =
            keys
                ?.json
                ?.split(' ')
                ?.getOrNull(1)
                ?.toLong() ?: 0

    fun list(): AccountSeen =
        account(
            epoch,
            keys,
            generations,
            contents.map { it == null },
            revision,
            contents.map { (it?.toByteArray()?.size ?: 0).toLong() },
            accountId,
        )

    fun slot(number: Int): SlotGot {
        val content = contents[number - 1]
        return SlotGot(SlotSeen(number, generations[number - 1], epoch, content == null), content?.toByteArray())
    }
}

/** Puts a reading of [hub] in line. The slots in [fails] fail with their reason. */
internal fun FakePort.answer(
    hub: OnHub,
    fails: Map<Int, Unread> = emptyMap(),
) {
    overviews += Asked.Got(hub.list())
    for (number in 1..SLOT_COUNT) {
        if (hub.contents[number - 1] == null) continue
        reads += fails[number]?.let { Asked.Failed(it) } ?: Asked.Got(hub.slot(number))
    }
}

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

    /** The Hub as each session sees it, the newest last. */
    val ports = ArrayList<FakePort>()

    /** Why the last tokens were not stored. */
    var storeFailure: LoginStore? = null

    private fun session(): OpenSession {
        val port = FakePort().also { ports += it }
        return OpenSession(port, ::storeFailure, ::signOut) { closedSessions += 1 }
    }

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

/** The files of a device that is signed in as [ACCOUNT_A], with the data key of [keys]. */
internal fun signedInFiles(keys: KeyStateSeen? = null): Secrets {
    val secrets = Secrets()
    secrets.files[HubVault.LOGIN] = HubSecretLayout.login(ACCOUNT_A, "old-token".toByteArray())
    if (keys != null) {
        secrets.files[HubVault.SLOT_KEY] =
            HubSecretLayout.slotKey(ACCOUNT_A, fingerprintOf(keys), dataKeyOf(keys))
    }
    return secrets
}

internal fun seen(
    keys: KeyStateSeen,
    first: Long?,
    second: Long?,
    third: Long?,
): DeviceRecord {
    val words = keys.json.split(' ')
    val mode = if (words[0] == "plain") AccountMode.PLAIN else AccountMode.ENCRYPTED
    return DeviceRecord(mode, words[1].toULong(), listOf(first, second, third).map { it?.toULong() })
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
    val envelope = FakeEnvelope()
    val kit =
        HubKit(door, vault, { record }, { remembered }, ::updateRecord, ::deleteRecord, envelope) { "phone" }
    var record = HubRecordState.New

    /** The record in memory, and as it is in the file. A test sets both before the device opens. */
    var remembered = HubRecord()
    var written = HubRecord()

    /** Whether the record cannot be written. */
    var recordFails = false

    /** Runs before each change of the record. */
    var beforeRecord: () -> Unit = {}

    /** Whether the damaged record cannot be deleted. */
    var recordStays = false

    /** Completing it ends the time a sign-out waits for the Hub. */
    val signOutWait = CompletableDeferred<Unit>()
    var connects = true
    var hasBrowser = true
    var time = 0L

    val logs = ArrayList<String>()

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
                log = logs::add,
                first = state,
                kit = kit.takeIf { state != HubState.Opening },
            )
    }

    val state: HubState
        get() = account.state.value

    private fun updateRecord(change: (HubRecord) -> HubRecord): Boolean {
        beforeRecord()
        val next = change(remembered)
        if (next == remembered && written == remembered) return true
        remembered = next
        if (recordFails) return false
        written = next
        return true
    }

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

    /** The Hub of the newest session. */
    val port: FakePort
        get() = door.ports.last()

    val signedIn: HubState.SignedIn
        get() = state as HubState.SignedIn

    /** The last reading that ended. */
    val last: SlotsState.Read
        get() = checkNotNull(signedIn.slots.last)

    val looks: List<SlotLook>
        get() = checkNotNull(last.view).shapes.map { it.look }

    /** Reads the account while the Hub has [hub]. */
    fun read(
        hub: OnHub,
        fails: Map<Int, Unread> = emptyMap(),
    ) {
        port.answer(hub, fails)
        read()
    }

    fun read() {
        account.read()
        settle()
    }

    fun unlock(passphrase: String) {
        account.unlock(passphrase.toCharArray())
        settle()
    }

    /** What the device remembers of [ACCOUNT_A]. */
    var seen: DeviceRecord?
        get() = remembered.accounts[ACCOUNT_A]?.seen
        set(value) {
            remembered = HubRecord(accounts = mapOf(ACCOUNT_A to HubAccountRecord(seen = value)))
            written = remembered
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
     * file is still there. The seat asks [port].
     */
    fun expired(
        accountId: String = ACCOUNT_A,
        atStart: Boolean = false,
        loginGone: Boolean = false,
        port: FakePort = FakePort(),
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
        return HubState.Expired(HubSeat(accountId, number, port, scope, io, main))
    }

    fun signIn(confirming: Confirming? = null) = account.signIn(WINDOW, confirming)

    /** Signs in through the browser, to the end. */
    fun signInWhole() {
        signIn()
        callback()
        settle()
    }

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
