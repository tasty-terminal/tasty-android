package dev.tasty.android.hub

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.MainThread
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import androidx.core.net.toUri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.tasty_account.HubClient
import uniffi.tasty_account.HubSetupFailure
import uniffi.tasty_account.limits
import java.nio.CharBuffer

/** What the app does with the Hub now. None of it shows an account in its text. */
internal sealed interface HubState {
    /** The record and the stored sign-in are being read, or nobody asked for them yet. */
    data object Opening : HubState

    /** The record of this device cannot be used. [why] is not [HubRecordState.usable]. */
    class RecordClosed(
        val why: HubRecordState,
    ) : HubState

    /**
     * The stored secrets cannot be read or written now. [under] is the page of a sign-in that was
     * given up for it, which comes back after, and [seated] the sign-in whose account was being read.
     * Both are null when the app was reading its stored sign-in.
     */
    class SecretsClosed(
        val why: SecretsWhy,
        val under: Start?,
        val seated: SignedIn? = null,
    ) : HubState

    /** Where a sign-in can start. [notice] is what the last one left to say. */
    sealed interface Start : HubState {
        val notice: LoginNotice?

        fun saying(notice: LoginNotice?): Start
    }

    /** Where there is a sign-in that can be ended on this device. */
    sealed interface Seated : HubState {
        val seat: HubSeat
    }

    class SignedOut(
        override val notice: LoginNotice? = null,
        /** What the sign-out before left to say. It stays until it is closed or another sign-in works. */
        val after: Set<SignOutNotice> = emptySet(),
    ) : Start {
        override fun saying(notice: LoginNotice?) = SignedOut(notice, after)
    }

    /** The Hub ended the sign-in of [seat], which still owns the files in the [HubVault]. */
    class Expired(
        override val seat: HubSeat,
        override val notice: LoginNotice? = null,
    ) : Start,
        Seated {
        override fun saying(notice: LoginNotice?) = Expired(seat, notice)
    }

    /** A sign-in that started from [under] is under way. */
    class SigningIn(
        val stage: LoginStage,
        val under: Start,
    ) : HubState

    class SignedIn(
        override val seat: HubSeat,
        val slots: SlotsState = SlotsState.Unread,
        /** How far the last passphrase came. A new reading does not change it. */
        val unlock: UnlockStage = UnlockStage.None,
    ) : Seated {
        fun with(
            slots: SlotsState = this.slots,
            unlock: UnlockStage = this.unlock,
        ) = SignedIn(seat, slots, unlock)

        /** This once the data key is gone. */
        fun relocked(): SignedIn {
            val last = slots.last ?: return this
            val view = last.view?.relocked()
            return if (view === last.view) this else with(slots.withLast(SlotsState.Read(last.reading, view)))
        }
    }

    /** The sign-in of [under] is being ended. */
    class SigningOut(
        val under: Seated,
        /**
         * Whether it stopped because a file could not be deleted. The Hub was not asked, and the
         * user tries again or goes back to [under].
         */
        val failed: Boolean,
    ) : HubState
}

/** The slots of an account that is signed in. */
internal sealed interface SlotsState {
    /** The last reading that ended; null when none has. */
    val last: Read?

    /** This with [read] in the place of [last]. */
    fun withLast(read: Read): SlotsState

    data object Unread : SlotsState {
        override val last: Read? = null

        override fun withLast(read: Read) = read
    }

    /** The account is being read. */
    class Loading(
        override val last: Read?,
    ) : SlotsState {
        override fun withLast(read: Read) = Loading(read)
    }

    class Read(
        val reading: Reading,
        /** Null unless [reading] is [Reading.Accepted]. */
        val view: AccountView? = null,
    ) : SlotsState {
        override val last: Read
            get() = this

        override fun withLast(read: Read) = read
    }
}

/** What became of the passphrase that was typed to open the slots. */
internal enum class UnlockStage {
    /** None was tried, or the slots are open. */
    None,
    Working,
    Wrong,

    /** The device did not have the memory for it. */
    NoMemory,
    Failed,
}

/** Something that could not be saved and that the user can stop hearing about ([HubNotes]). */
internal enum class UnsavedNote { Record, SlotKey }

/** What the page after a sign-out says. */
internal enum class SignOutNotice {
    /** The record of this device was deleted too. */
    Forgot,

    /** The Hub did not confirm it, so it may still count this device as connected. */
    Left,
}

/** What the app needs to use one Hub; one for the process. */
internal class HubKit(
    val door: HubDoor,
    val vault: HubVault,
    val readRecord: () -> HubRecordState,
    /** The record. Only after a usable one was read, like [updateRecord]. */
    val record: () -> HubRecord,
    /** Changes the record and writes it; false when it is only in memory. */
    val updateRecord: ((HubRecord) -> HubRecord) -> Boolean,
    /** Deletes the damaged record; false when it is still there. Only after the files of [vault]. */
    val deleteRecord: () -> Boolean,
    val envelope: HubEnvelope,
    /** The device name to send with a sign-in. Only after a usable record was read. */
    val deviceName: () -> String?,
)

/** What the activity that got an address does: bring the app to the front, and which window first. */
internal data class CallbackAnswer(
    val toFront: Boolean,
    val taskId: Int?,
)

/**
 * The app's sign-in to Tasty Hub. It belongs to the app process and not to a page, so it goes on
 * while the browser is in front and while a window is made again. An attempt to sign in is only in
 * memory: when the process ends, it has to be started again.
 *
 * The calls are for the main thread and do not block. [state] changes only there.
 */
internal class HubAccount(
    /** Makes the kit, once it can; null when the Hub cannot be used now. */
    private val connect: () -> HubKit?,
    /** Opens an address; false when no app does. */
    private val browser: (String) -> Boolean,
    /** In milliseconds, also while the device sleeps. */
    private val now: () -> Long = SystemClock::elapsedRealtime,
    /** When to look at the time while the browser is waited for. */
    private val ticks: Flow<Unit> = everySecond(),
    /** Returns when a sign-out has waited long enough for the Hub. */
    private val signOutWait: suspend () -> Unit = { delay(SIGN_OUT_WAIT_MS) },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val log: (String) -> Unit = { Log.w(TAG, it) },
    first: HubState = HubState.Opening,
    /** For a [first] state that comes after reading. */
    private var kit: HubKit? = null,
) {
    /** One attempt to sign in. It was given up when it is not [attempt] any more. */
    private class Attempt(
        val login: LoginHandle,
        /** The window it was started in. */
        val taskId: Int,
        val confirming: Confirming?,
        val startedAt: Long,
        val under: HubState.Start,
    ) {
        var stage = LoginStage.Waiting
        var clock: Job? = null
    }

    private val all = MutableStateFlow(first)
    val state: StateFlow<HubState> = all.asStateFlow()

    private val said = MutableStateFlow(HubNotes())

    /** What was not saved on this device, and whether the passphrase was changed elsewhere. */
    val notes: StateFlow<HubNotes> = said.asStateFlow()

    private val slotKey = HeldKey()

    // All of these only on the main thread, but for the last.
    private var attempt: Attempt? = null

    /** The session of the seat that is signed in. */
    private var session: OpenSession? = null

    /** Whether files are being read. */
    private var reading = false

    /**
     * The seat that reads the stored sign-in, also to forget it; the same one when it is read again,
     * until its files were deleted. Only while [reading].
     */
    private var firstSeat: Long? = null

    // Opening

    /** Reads what this device has of the Hub, the first time it is called. */
    @MainThread
    fun open() {
        if (all.value == HubState.Opening) load()
    }

    /**
     * Reads again what could not be read. After a sign-in that was given up this only looks whether
     * the data key can be read now: its tokens are gone, and no new sign-in starts by itself. A
     * sign-in whose account was being read goes on, and the account is read again.
     */
    @MainThread
    fun retry() {
        when (val closed = all.value) {
            is HubState.RecordClosed -> {
                load()
            }

            is HubState.SecretsClosed -> {
                when {
                    closed.seated != null -> reopen(closed.seated)
                    closed.under != null -> probe(closed.under)
                    else -> load()
                }
            }

            HubState.Opening,
            is HubState.SignedOut,
            is HubState.Expired,
            is HubState.SigningIn,
            is HubState.SignedIn,
            is HubState.SigningOut,
            -> {}
        }
    }

    private fun load() {
        if (reading) return
        reading = true
        all.value = HubState.Opening
        val before = kit
        scope.launch(io) {
            val used = before ?: connect()
            val opened = if (used == null) Opened(HubState.SecretsClosed(SecretsWhy.Unread, null)) else opened(used)
            withContext(main) {
                reading = false
                kit = used
                session = opened.session
                all.value = opened.state
            }
        }
    }

    private class Opened(
        val state: HubState,
        val session: OpenSession? = null,
    )

    /** The record comes first: with one that cannot be used nothing else is read. */
    @WorkerThread
    private fun opened(kit: HubKit): Opened {
        val record = kit.readRecord()
        if (!record.usable) return Opened(HubState.RecordClosed(record))
        val vaultSeat = firstSeat ?: kit.vault.newSeat().also { firstSeat = it }
        return stored(kit, vaultSeat)
    }

    @WorkerThread
    private fun stored(
        kit: HubKit,
        vaultSeat: Long,
    ): Opened =
        when (val read = kit.vault.readLogin(vaultSeat)) {
            is VaultRead.Found -> {
                read.value.use { restored(kit, vaultSeat, it) }
            }

            VaultRead.Missing,
            VaultRead.KeyLost,
            -> {
                kit.vault.close(vaultSeat)
                Opened(HubState.SignedOut())
            }

            VaultRead.Locked -> {
                Opened(HubState.SecretsClosed(SecretsWhy.Store, under = null))
            }

            VaultRead.Failed -> {
                Opened(HubState.SecretsClosed(SecretsWhy.Unread, under = null))
            }
        }

    @WorkerThread
    private fun restored(
        kit: HubKit,
        vaultSeat: Long,
        login: StoredLogin,
    ): Opened {
        val session = kit.door.restore(login, vaultSeat)
        return when {
            session != null -> {
                Opened(HubState.SignedIn(seat(login.accountId, vaultSeat, session)), session)
            }

            // Like a damaged file: it is deleted, and the device is signed out.
            kit.vault.clearLogin(vaultSeat) -> {
                kit.vault.close(vaultSeat)
                Opened(HubState.SignedOut())
            }

            else -> {
                Opened(HubState.SecretsClosed(SecretsWhy.Unread, under = null))
            }
        }
    }

    private fun seat(
        accountId: String,
        vaultSeat: Long,
        session: OpenSession,
    ) = HubSeat(accountId, vaultSeat, session.port, scope, io, main)

    private fun probe(under: HubState.Start) {
        val vault = kit?.vault
        if (reading || vault == null) return
        reading = true
        scope.launch(io) {
            val after = afterProbe(vault.probeSlotKey())
            withContext(main) {
                reading = false
                all.value =
                    when (after) {
                        AfterProbe.Back -> under.saying(LoginNotice.NotKept)
                        is AfterProbe.Stay -> HubState.SecretsClosed(after.why, under)
                    }
            }
        }
    }

    /** Looks whether the secrets can be read again, and then reads the account of [seated]. */
    private fun reopen(seated: HubState.SignedIn) {
        val used = kit
        if (reading || used == null) return
        reading = true
        scope.launch(io) {
            // The session still has the token, so only whether it can be read counts.
            val read = used.vault.readLogin(seated.seat.vaultSeat)
            if (read is VaultRead.Found) read.value.close()
            if (read == VaultRead.Missing || read == VaultRead.KeyLost) lose(used, seated.seat)
            withContext(main) {
                reading = false
                when (read) {
                    is VaultRead.Found -> {
                        all.value = seated
                        read()
                    }

                    VaultRead.Missing,
                    VaultRead.KeyLost,
                    -> {
                        lost(seated.seat)
                    }

                    VaultRead.Locked -> {
                        all.value = HubState.SecretsClosed(SecretsWhy.Store, null, seated)
                    }

                    VaultRead.Failed -> {
                        all.value = HubState.SecretsClosed(SecretsWhy.Unread, null, seated)
                    }
                }
            }
        }
    }

    /** Drops what [seat] had in memory, after its sign-in was gone from the device. Before [lost]. */
    @WorkerThread
    private fun lose(
        kit: HubKit,
        seat: HubSeat,
    ) {
        // The seat ends here, so it does not touch the key of the next sign-in.
        seat.dropKey(last = { true }, erase = ::dropSlotKey)
        kit.vault.close(seat.vaultSeat)
    }

    /** Signs out without asking the Hub, because the sign-in of [seat] is gone from the device. */
    @MainThread
    private fun lost(seat: HubSeat) {
        seat.close()
        val open = session
        session = null
        if (open != null) scope.launch(io) { open.close() }
        all.value = HubState.SignedOut()
    }

    @WorkerThread
    private fun dropSlotKey() {
        slotKey.drop()
        said.update { it.withoutKey().copy(keysChanged = false) }
    }

    // The slots

    /** Reads the account and opens its slots. While it is being read this does nothing. */
    @MainThread
    fun read() {
        val page = all.value as? HubState.SignedIn ?: return
        if (page.slots is SlotsState.Loading) return
        all.value = page.with(slots = SlotsState.Loading(page.slots.last))
        job(page.seat, ::notRead) { kit, reader -> readAndShow(kit, reader) }
    }

    /**
     * Opens the slots with [passphrase], under the newest key state that was read. [passphrase] is
     * cleared. Nothing is computed when a data key is here by now, or none is needed any more.
     */
    @MainThread
    fun unlock(passphrase: CharArray) {
        val page = all.value as? HubState.SignedIn
        val waits =
            page
                ?.slots
                ?.last
                ?.view
                ?.locked == true && page.unlock != UnlockStage.Working
        if (page == null || !waits) {
            passphrase.fill(CLEARED)
            return
        }
        val typed = utf8(passphrase)
        passphrase.fill(CLEARED)
        // Not when its turn comes: a sign-out while it waits in the line must count.
        val keyNumber = page.seat.keyNumberNow()
        all.value = page.with(unlock = UnlockStage.Working)
        job(
            page.seat,
            { it.with(unlock = UnlockStage.Failed) },
        ) { _, reader -> unlockAndShow(reader, typed, keyNumber) }
            // Also when its turn never comes.
            .invokeOnCompletion { typed.fill(0) }
    }

    /**
     * Deletes what this device remembers of the account, and reads it as if for the first time. For
     * an account or a slot that is older than what was seen. When the data key cannot be deleted
     * everything stays as it was.
     */
    @MainThread
    fun forgetSeen() {
        val page = all.value as? HubState.SignedIn ?: return
        val last = (page.slots as? SlotsState.Read)?.takeIf { it.canForget } ?: return
        all.value = page.with(slots = SlotsState.Loading(last))
        job(page.seat, ::notRead) { kit, reader ->
            if (with(reader) { forgetAccount() }) {
                readAndShow(kit, reader)
            } else {
                show { change(page.seat) { it.with(slots = last) } }
            }
        }
    }

    /** The user closed [which] of what the page says was not saved. */
    @MainThread
    fun closeNote(which: UnsavedNote) =
        said.update {
            when (which) {
                UnsavedNote.Record -> it.copy(record = it.record.closed())
                UnsavedNote.SlotKey -> it.copy(slotKey = it.slotKey.closed())
            }
        }

    /** Puts [work] in the line of [seat]. When it fails the page becomes what [failed] makes of it. */
    private fun job(
        seat: HubSeat,
        failed: (HubState.SignedIn) -> HubState.SignedIn,
        work: suspend HubSeat.SeatJob.(HubKit, HubReader) -> Unit,
    ): Job {
        // Whoever is signed in has it.
        val used = checkNotNull(kit)
        val reader = reader(seat, used)
        val ended = seat.submit(Errand()) { work(used, reader) }
        scope.launch(main) {
            val end = ended.await()
            if (end is Ended.Failed) {
                log("a job failed: ${end.cause.javaClass.simpleName}")
                change(seat, failed)
            }
        }
        return ended
    }

    /** Reads for [seat] with the data key and the notes that all sign-ins share. */
    @VisibleForTesting
    fun reader(
        seat: HubSeat,
        kit: HubKit,
    ) = HubReader(seat, kit, slotKey, said)

    private fun notRead(page: HubState.SignedIn) =
        page.with(slots = SlotsState.Read(Reading.NotRead(Unread.Unreadable)))

    private suspend fun HubSeat.SeatJob.readAndShow(
        kit: HubKit,
        reader: HubReader,
    ) {
        val seat = reader.seat
        val end = with(reader) { readAccount() }
        if (end == ReadEnd.NotRead(Unread.Expired)) files { kit.vault.close(seat.vaultSeat) }
        if (end == ReadEnd.SignInLost) files { lose(kit, seat) }
        show {
            when (end) {
                is ReadEnd.Accepted -> {
                    val read = SlotsState.Read(Reading.Accepted(end.view.snapshot), end.view.ifKeyHere(seat))
                    change(seat) { it.with(slots = read) }
                }

                is ReadEnd.Refused -> {
                    change(seat) { it.with(slots = SlotsState.Read(Reading.Refused(end.why))) }
                }

                is ReadEnd.NotRead -> {
                    showNotRead(seat, end.why)
                }

                is ReadEnd.SecretsClosed -> {
                    closeSecrets(seat, end.why)
                }

                ReadEnd.SignInLost -> {
                    if (signingOut(seat)) change(seat) { it.with(slots = STORE_CLOSED) } else lost(seat)
                }
            }
        }
    }

    private fun showNotRead(
        seat: HubSeat,
        why: Unread,
    ) {
        when (why) {
            // The data key stays, for when the same account signs in again.
            Unread.Expired -> {
                seat.close()
                change(seat) { HubState.Expired(seat) }
            }

            Unread.Store -> {
                closeSecrets(seat, session?.storeFailure?.invoke().secretsWhy())
            }

            Unread.Offline,
            Unread.Busy,
            Unread.Unreadable,
            -> {
                change(seat) { it.with(slots = SlotsState.Read(Reading.NotRead(why))) }
            }
        }
    }

    /** The screen of the secure storage, unless a sign-out is there: then its page says it after. */
    private fun closeSecrets(
        seat: HubSeat,
        why: SecretsWhy,
    ) {
        val page = all.value
        if (page is HubState.SignedIn && page.seat === seat) {
            // A passphrase that waits in the line has no page to open any more.
            val unlock = if (page.unlock == UnlockStage.Working) UnlockStage.None else page.unlock
            val before = page.with(page.slots.last ?: SlotsState.Unread, unlock)
            all.value = HubState.SecretsClosed(why, under = null, seated = before)
        } else {
            change(seat) { it.with(slots = STORE_CLOSED) }
        }
    }

    private suspend fun HubSeat.SeatJob.unlockAndShow(
        reader: HubReader,
        typed: ByteArray,
        keyNumber: Long,
    ) {
        val seat = reader.seat
        // A reading that was in the line before this has shown its result by now.
        val now = signedIn(seat)?.slots?.last?.view
        val end = if (now == null) UnlockEnd.Failed else with(reader) { unlockSlots(now, typed, keyNumber) }
        show {
            change(seat) { page ->
                when (end) {
                    is UnlockEnd.Open -> {
                        val read = SlotsState.Read(Reading.Accepted(end.view.snapshot), end.view.ifKeyHere(seat))
                        page.with(page.slots.withLast(read), UnlockStage.None)
                    }

                    UnlockEnd.NotNeeded -> {
                        page.with(unlock = UnlockStage.None)
                    }

                    UnlockEnd.Wrong -> {
                        page.with(unlock = UnlockStage.Wrong)
                    }

                    UnlockEnd.NoMemory -> {
                        page.with(unlock = UnlockStage.NoMemory)
                    }

                    UnlockEnd.Failed -> {
                        page.with(unlock = UnlockStage.Failed)
                    }
                }
            }
        }
    }

    /** A sign-out may have deleted the key after the slots were opened with it. */
    private fun AccountView.ifKeyHere(seat: HubSeat): AccountView =
        if (needsKeyOf == null || slotKey.has(seat.accountId, needsKeyOf)) this else relocked()

    /** The page of [seat], also below a sign-out that is under way; null when it is not signed in. */
    private fun signedIn(seat: HubSeat): HubState.SignedIn? {
        val now = all.value
        val page = if (now is HubState.SigningOut) now.under else now
        return (page as? HubState.SignedIn)?.takeIf { it.seat === seat }
    }

    /** Whether a sign-out of [seat] is running, which finds out by itself what is on the device. */
    private fun signingOut(seat: HubSeat): Boolean =
        (all.value as? HubState.SigningOut)?.let { it.under.seat === seat && !it.failed } == true

    /** Changes the page of [seat], also below a sign-out that is under way. */
    @MainThread
    private fun change(
        seat: HubSeat,
        to: (HubState.SignedIn) -> HubState.Seated,
    ) {
        val page = signedIn(seat) ?: return
        val now = all.value
        all.value = if (now is HubState.SigningOut) HubState.SigningOut(to(page), now.failed) else to(page)
    }

    // Signing in

    /**
     * Opens the browser to sign in, from the window [taskId]. With [confirming] only its account may
     * sign in, and anything else leaves the page as it is.
     */
    @MainThread
    fun signIn(
        taskId: Int,
        confirming: Confirming? = null,
    ) {
        val from = all.value as? HubState.Start ?: return
        val door = kit?.door ?: return
        // What the last attempt left to say is over.
        val under = from.saying(null)
        val login = door.startLogin()
        if (login == null) {
            all.value = under.saying(LoginNotice.Unfinished)
            return
        }
        val started = Attempt(login, taskId, confirming, now(), under)
        attempt = started
        all.value = HubState.SigningIn(LoginStage.Waiting, under)
        if (browser(login.url)) {
            started.clock = scope.launch(main) { ticks.collect { checkTime() } }
        } else {
            leave(started, under.saying(LoginNotice.NoBrowser))
        }
    }

    /** Opens the same address again. */
    @MainThread
    fun reopenBrowser() {
        val waiting = attempt?.takeIf { it.stage == LoginStage.Waiting } ?: return
        if (!browser(waiting.login.url)) leave(waiting, waiting.under.saying(LoginNotice.NoBrowser))
    }

    /** Gives the attempt up, unless its tokens are being stored already. */
    @MainThread
    fun cancelSignIn() {
        val current = attempt ?: return
        if (current.stage != LoginStage.Storing) leave(current, current.under)
    }

    /** Ends an attempt that waited too long. Also for when the app comes to the front. */
    @MainThread
    fun checkTime() {
        val waiting = attempt?.takeIf { it.stage == LoginStage.Waiting } ?: return
        if (timedOut(waiting.startedAt, now()) || waiting.login.ended()) end(waiting, LoginEnd.TimedOut)
    }

    /**
     * Takes the address [text] that came back to the app, from the Hub or from any other app. [alone]
     * is whether this process has had no window yet.
     */
    @MainThread
    fun callback(
        text: String?,
        alone: Boolean,
    ): CallbackAnswer {
        val current = attempt
        beforeCheck(current?.stage, alone)?.let { return CallbackAnswer(it.toFront, current?.taskId) }
        val used = kit
        if (current == null || used == null) return CallbackAnswer(toFront = false, taskId = null)
        val check = checkInTime(current, text.orEmpty())
        val step = afterCheck(check)
        when (val act = step.act) {
            CallbackAct.Drop,
            CallbackAct.KeepWaiting,
            -> Unit

            is CallbackAct.End -> end(current, act.end)

            CallbackAct.Exchange -> (check as? CallbackCheck.Approved)?.let { exchange(used, current, it.grant) }
        }
        return CallbackAnswer(step.toFront, current.taskId)
    }

    /**
     * What the client makes of [text], unless it answers an attempt that waited too long: then that is
     * over, also when the client's own time or the next [checkTime] did not end it yet.
     */
    private fun checkInTime(
        current: Attempt,
        text: String,
    ): CallbackCheck {
        val check = current.login.check(text)
        if (check == CallbackCheck.Ignored || !timedOut(current.startedAt, now())) return check
        (check as? CallbackCheck.Approved)?.grant?.close()
        return CallbackCheck.Ended
    }

    private fun exchange(
        kit: HubKit,
        current: Attempt,
        grant: GrantHandle,
    ) {
        // From here on the attempt has its answer, so its time does not count.
        current.clock?.cancel()
        goOn(current, LoginStage.Exchanging)
        scope.launch(io) {
            when (val exchanged = grant.use { kit.door.exchange(it, kit.deviceName()) }) {
                is Exchanged.Failed -> withContext(main) { end(current, exchanged.why.end()) }
                is Exchanged.Got -> exchanged.tokens.use { keep(kit, current, it, exchanged.accountId) }
            }
        }
    }

    /** Stores [tokens] and begins their session, or has the Hub forget them. Runs on [io]. */
    private suspend fun keep(
        kit: HubKit,
        current: Attempt,
        tokens: TokensHandle,
        accountId: String,
    ) {
        val stopped = withContext(main) { beforeStoring(current, accountId) }
        val end = stopped ?: store(kit, current, tokens, accountId)
        if (end.revokes) kit.door.revoke(tokens)
    }

    /** Why [current] is not to be stored; null when it is, and then it can no longer be cancelled. */
    private fun beforeStoring(
        current: Attempt,
        accountId: String,
    ): LoginEnd? {
        if (attempt !== current) return LoginEnd.Late
        if (current.confirming != null && current.confirming.accountId != accountId) {
            end(current, LoginEnd.OtherAccount)
            return LoginEnd.OtherAccount
        }
        goOn(current, LoginStage.Storing)
        return null
    }

    private suspend fun store(
        kit: HubKit,
        current: Attempt,
        tokens: TokensHandle,
        accountId: String,
    ): LoginEnd {
        val vaultSeat = kit.vault.newSeat()
        return when (val started = kit.door.start(tokens, vaultSeat)) {
            is Started.NotStored -> {
                kit.vault.close(vaultSeat)
                started.why.end().also { withContext(main) { end(current, it) } }
            }

            is Started.Open -> {
                val seat = seat(accountId, vaultSeat, started.session)
                val before = (current.under as? HubState.Expired)?.seat
                // A key that the seat before is still computing is not kept after this. The key of the
                // same account stays, also when it could not be written yet.
                before?.dropKey(last = { true }) {}
                if (before?.accountId != accountId) dropSlotKey()
                val old =
                    withContext(main) {
                        before?.close()
                        leave(current, HubState.SignedIn(seat))
                        session.also { session = started.session }
                    }
                old?.close()
                LoginEnd.Done
            }
        }
    }

    private fun goOn(
        current: Attempt,
        stage: LoginStage,
    ) {
        current.stage = stage
        all.value = HubState.SigningIn(stage, current.under)
    }

    /** Shows how [current] ended, unless it was given up before. */
    private fun end(
        current: Attempt,
        end: LoginEnd,
    ) {
        if (attempt !== current) return
        val under = current.under
        leave(
            current,
            if (end.secrets != null) HubState.SecretsClosed(end.secrets, under) else under.saying(end.notice),
        )
    }

    private fun leave(
        current: Attempt,
        next: HubState,
    ) {
        attempt = null
        current.clock?.cancel()
        current.login.close()
        all.value = next
    }

    /** The user closed what the last attempt left to say. */
    @MainThread
    fun closeNotice() {
        val start = all.value as? HubState.Start ?: return
        if (start.notice != null) all.value = start.saying(null)
    }

    // Signing out

    /**
     * Ends the sign-in: deletes its data key and then its tokens from the device, and only after both
     * asks the Hub to end it too. Also tries again after one that failed, from the beginning.
     */
    @MainThread
    fun signOut() {
        val now = all.value
        val under = now as? HubState.Seated ?: (now as? HubState.SigningOut)?.takeIf { it.failed }?.under ?: return
        val vault = kit?.vault ?: return
        all.value = HubState.SigningOut(under, failed = false)
        scope.launch(io) {
            val seat = under.seat
            val end =
                // The seat ends with these two. After any other result it stays, and the user can try again.
                seat.dropKey(last = { it == SignOut.Done || it == SignOut.NotOwner }) {
                    // The key in memory goes once its file is gone.
                    vault.signOut(seat.vaultSeat).also { if (it != SignOut.SlotKeyLeft) dropSlotKey() }
                }
            withContext(main) {
                // A reading may have ended meanwhile.
                val page = (all.value as? HubState.SigningOut)?.under ?: under
                when (end) {
                    SignOut.SlotKeyLeft -> {
                        all.value = HubState.SigningOut(page, failed = true)
                    }

                    SignOut.LoginLeft -> {
                        val locked = if (page is HubState.SignedIn) page.relocked() else page
                        all.value = HubState.SigningOut(locked, failed = true)
                    }

                    // A seat that owns nothing has no files left on the device.
                    SignOut.Done,
                    SignOut.NotOwner,
                    -> {
                        finish(page)
                    }
                }
            }
        }
    }

    /** Goes back from a sign-out that failed. */
    @MainThread
    fun cancelSignOut() {
        val stopped = (all.value as? HubState.SigningOut)?.takeIf { it.failed } ?: return
        all.value = stopped.under
    }

    /** Ends what [under] had in memory, after its files were deleted. */
    @MainThread
    private suspend fun finish(under: HubState.Seated) {
        under.seat.close()
        val open = session
        session = null
        val told =
            when (under) {
                is HubState.SignedIn -> open == null || tell(open)

                // The Hub ended it already.
                is HubState.Expired -> true.also { if (open != null) scope.launch(io) { open.close() } }
            }
        all.value = HubState.SignedOut(after = if (told) emptySet() else setOf(SignOutNotice.Left))
    }

    /**
     * Has the Hub end the sign-in of [open], and closes it. False when the Hub did not confirm it in
     * time; the request still goes on to its end then, and its answer is thrown away.
     */
    private suspend fun tell(open: OpenSession): Boolean {
        // The first of the two counts.
        val told = CompletableDeferred<Boolean>()
        scope.launch(io) { told.complete(open.use { it.signOut() }) }
        val wait =
            scope.launch(main) {
                signOutWait()
                told.complete(false)
            }
        return told.await().also { wait.cancel() }
    }

    /**
     * Deletes a damaged record, and before it the data key and the stored sign-in, which the Hub is
     * asked to end. When something cannot be deleted the record stays closed, and this can be called
     * again.
     */
    @MainThread
    fun forgetDevice() {
        val closed = all.value as? HubState.RecordClosed ?: return
        val used = kit
        if (closed.why != HubRecordState.Bad || reading || used == null) return
        reading = true
        all.value = HubState.Opening
        scope.launch(io) {
            val forgotten = forget(used)
            withContext(main) {
                val open = forgotten.session
                val next =
                    if (forgotten.all) {
                        val left = SignOutNotice.Left.takeIf { open != null && !tell(open) }
                        HubState.SignedOut(after = setOfNotNull(SignOutNotice.Forgot, left))
                    } else {
                        // The tokens are gone from the device all the same.
                        if (open != null) scope.launch(io) { open.use { it.signOut() } }
                        HubState.RecordClosed(HubRecordState.Bad)
                    }
                reading = false
                all.value = next
            }
        }
    }

    private class Forgotten(
        /** Whether the record is gone too. */
        val all: Boolean,
        /** For the sign-in that was deleted; null when there was none that could be read. */
        val session: OpenSession? = null,
    )

    @WorkerThread
    private fun forget(kit: HubKit): Forgotten {
        val vault = kit.vault
        val vaultSeat = firstSeat ?: vault.newSeat().also { firstSeat = it }
        // Read before it is deleted, because the Hub is asked last.
        val login = (vault.readLogin(vaultSeat) as? VaultRead.Found)?.value
        return login.use { stored ->
            if (vault.forget(vaultSeat) != SignOut.Done) return Forgotten(all = false)
            // This seat owned the files and cannot read them again.
            vault.close(vaultSeat)
            firstSeat = null
            val gone = kit.deleteRecord()
            if (gone) {
                slotKey.drop()
                said.value = HubNotes()
            }
            Forgotten(gone, stored?.let { kit.door.restore(it, vaultSeat) })
        }
    }

    /** The user closed [which] of what the last sign-out left to say. */
    @MainThread
    fun closeNotice(which: SignOutNotice) {
        val page = all.value as? HubState.SignedOut ?: return
        if (which in page.after) all.value = HubState.SignedOut(page.notice, page.after - which)
    }

    companion object {
        private const val ADDRESS = "https://hub.tasty.zilhak.org"
        private const val TAG = "HubAccount"
        private const val SIGN_OUT_WAIT_MS = 5_000L
        private const val CLEARED = '\u0000'
        private val STORE_CLOSED = SlotsState.Read(Reading.NotRead(Unread.Store))

        @Volatile private var app: HubAccount? = null

        /** The one of this process. */
        fun of(context: Context): HubAccount =
            app ?: synchronized(this) {
                app ?: context.applicationContext
                    .let { ctx -> HubAccount({ connect(ctx) }, { openBrowser(ctx, it) }) }
                    .also { app = it }
            }

        /** Puts [account] in the place of the one of this process; null has it made again. */
        @VisibleForTesting
        fun replace(account: HubAccount?) = synchronized(this) { app = account }

        @WorkerThread
        private fun connect(context: Context): HubKit? {
            if (!HubTls.init(context)) return null
            val client =
                try {
                    HubClient(ADDRESS)
                } catch (e: HubSetupFailure) {
                    Log.w(TAG, "the Hub client is not ready: ${e.javaClass.simpleName}")
                    return null
                }
            val address = client.address()
            val vault = HubVault.forHub(context, address)
            val record = HubRecordFile.forHub(context, address, vault)
            return HubKit(
                door = HubFfiDoor(client, vault),
                vault = vault,
                readRecord = record::read,
                record = record::record,
                updateRecord = record::update,
                deleteRecord = record::deleteDamaged,
                envelope = FfiEnvelope(),
            ) {
                sendableDeviceName(record.record().deviceName, Build.MODEL, limits().deviceNameChars.toInt())
            }
        }

        private fun openBrowser(
            context: Context,
            url: String,
        ): Boolean =
            try {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, url.toUri())
                        .addCategory(Intent.CATEGORY_BROWSABLE)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                true
            } catch (_: ActivityNotFoundException) {
                false
            }

        private fun everySecond(): Flow<Unit> =
            flow {
                while (true) {
                    delay(1000)
                    emit(Unit)
                }
            }
    }
}

/** Whether the user may have the record of the account deleted for this. */
private val SlotsState.Read.canForget: Boolean
    get() =
        when (reading) {
            is Reading.Accepted -> {
                reading.snapshot.slots.any { it.older }
            }

            is Reading.Refused -> {
                when (reading.why) {
                    Refusal.Missing,
                    Refusal.Stale,
                    -> true

                    // Turning the passphrase off always begins a new key epoch, so this is no older state.
                    Refusal.PlainClaim,
                    Refusal.KeyNewer,
                    Refusal.KeyBad,
                    -> false
                }
            }

            is Reading.NotRead -> {
                false
            }
        }

private fun LoginStore?.secretsWhy(): SecretsWhy =
    when (this) {
        LoginStore.Locked,
        LoginStore.SlotKeyLocked,
        -> SecretsWhy.Store

        LoginStore.Stored,
        LoginStore.Refused,
        LoginStore.Failed,
        LoginStore.SlotKeyUnread,
        null,
        -> SecretsWhy.Unread
    }

/** [text] as UTF-8. The caller clears both. */
private fun utf8(text: CharArray): ByteArray {
    val buffer = Charsets.UTF_8.encode(CharBuffer.wrap(text))
    val bytes = ByteArray(buffer.remaining())
    buffer.get(bytes)
    buffer.array().fill(0)
    return bytes
}
