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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.tasty_account.HubClient
import uniffi.tasty_account.HubSetupFailure
import uniffi.tasty_account.limits

/** What the app does with the Hub now. None of it shows an account in its text. */
internal sealed interface HubState {
    /** The record and the stored sign-in are being read, or nobody asked for them yet. */
    data object Opening : HubState

    /** The record of this device cannot be used. [why] is not [HubRecordState.usable]. */
    class RecordClosed(
        val why: HubRecordState,
    ) : HubState

    /**
     * The stored secrets cannot be read now. [under] is the page of a sign-in that was given up for
     * it, which comes back after; null when the app was reading its stored sign-in.
     */
    class SecretsClosed(
        val why: SecretsWhy,
        val under: Start?,
    ) : HubState

    /** Where a sign-in can start. [notice] is what the last one left to say. */
    sealed interface Start : HubState {
        val notice: LoginNotice?

        fun saying(notice: LoginNotice?): Start
    }

    class SignedOut(
        override val notice: LoginNotice? = null,
    ) : Start {
        override fun saying(notice: LoginNotice?) = SignedOut(notice)
    }

    /** The Hub ended the sign-in of [seat], which still owns the files in the [HubVault]. */
    class Expired(
        val seat: HubSeat,
        override val notice: LoginNotice? = null,
    ) : Start {
        override fun saying(notice: LoginNotice?) = Expired(seat, notice)
    }

    /** A sign-in that started from [under] is under way. */
    class SigningIn(
        val stage: LoginStage,
        val under: Start,
    ) : HubState

    class SignedIn(
        val seat: HubSeat,
    ) : HubState
}

/** What the app needs to use one Hub; one for the process. */
internal class HubKit(
    val door: HubDoor,
    val vault: HubVault,
    val readRecord: () -> HubRecordState,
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
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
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

    // All of these only on the main thread, but for the last.
    private var attempt: Attempt? = null

    /** The session of the seat that is signed in. */
    private var session: OpenSession? = null

    /** Whether files are being read. */
    private var reading = false

    /** The seat that reads the stored sign-in; the same one when it is read again. Only while [reading]. */
    private var firstSeat: Long? = null

    // Opening

    /** Reads what this device has of the Hub, the first time it is called. */
    @MainThread
    fun open() {
        if (all.value == HubState.Opening) read()
    }

    /**
     * Reads again what could not be read. After a sign-in that was given up this only looks whether
     * the data key can be read now: its tokens are gone, and no new sign-in starts by itself.
     */
    @MainThread
    fun retry() {
        when (val closed = all.value) {
            is HubState.RecordClosed -> read()

            is HubState.SecretsClosed -> if (closed.under == null) read() else probe(closed.under)

            HubState.Opening,
            is HubState.SignedOut,
            is HubState.Expired,
            is HubState.SigningIn,
            is HubState.SignedIn,
            -> Unit
        }
    }

    private fun read() {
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
                val old =
                    withContext(main) {
                        (current.under as? HubState.Expired)?.seat?.close()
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

    companion object {
        private const val ADDRESS = "https://hub.tasty.zilhak.org"
        private const val TAG = "HubAccount"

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
            return HubKit(HubFfiDoor(client, vault), vault, record::read) {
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
