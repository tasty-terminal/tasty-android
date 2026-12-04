package dev.tasty.android.ui.remote

import androidx.annotation.WorkerThread
import dev.tasty.android.AppNet
import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.AttemptStatus
import dev.tasty.android.net.HostEndpoint
import dev.tasty.android.net.HostEndpoints
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.Registered
import dev.tasty.android.net.ReopenReason
import dev.tasty.android.net.SshCause
import dev.tasty.android.net.SshDiagnosis
import dev.tasty.android.net.SshNotice
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.StopReason
import dev.tasty.android.net.UserNameProposal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uniffi.tasty_net.SshPurposeInput

/** The connection row of a host page: the last result, or the check under way. */
sealed interface CheckRow {
    data object Never : CheckRow

    /** Connected and SFTP opened; the session was closed right after. */
    data object Ok : CheckRow

    data object Failed : CheckRow

    data object Cancelled : CheckRow

    /** The app closed it in the background; it opens again once when the app comes back. */
    data object Closed : CheckRow

    data object Opening : CheckRow

    /** In line behind [ahead] (null between two). */
    data class Queued(
        val ahead: AttemptInfo?,
    ) : CheckRow
}

/** The band a check leaves over the host page; [checkFeedback] gives its words and buttons. */
sealed interface CheckBand {
    /** The open failed with [failure]. */
    data class Failure(
        val failure: OpenFailure,
    ) : CheckBand

    /** Writing the user name failed with [failure]. */
    data class UserNotWritten(
        val failure: SshFileException,
    ) : CheckBand

    /** Closed in the background; it opens again once when the app comes back. */
    data object Background : CheckBand

    /** The network is gone while the check runs; it waits for one. */
    data object NoNetworkWaiting : CheckBand

    /** Closed for want of a network; [back] says one came back since. */
    data class NoNetwork(
        val back: Boolean,
    ) : CheckBand

    data object NetworkChanged : CheckBand
}

/**
 * What a check shows: the row, the band, the user name popup ([userName]) and whether the host
 * is gone ([gone]), in which case the page shows only that.
 */
data class CheckState(
    val row: CheckRow = CheckRow.Never,
    val band: CheckBand? = null,
    val userName: UserNameProposal? = null,
    val gone: Boolean = false,
)

/** One open of a check, as [HostCheck] runs it. */
interface CheckAttempt {
    val status: StateFlow<AttemptStatus>

    fun cancel()

    fun cancelAhead(ahead: AttemptInfo)

    /** Runs it; an opened session is closed before this returns, so only the result is left. */
    @WorkerThread
    fun await(): OpenResult<Unit>
}

/** What a check needs of the app's connections, so its rules can be tested with a fake. */
interface CheckLine {
    /** Starts an SFTP open of the host for [owner]. */
    fun start(owner: SshOwner): CheckAttempt

    /** Where the host connects in effect, as the configuration reads now, or null when it does not say. */
    @WorkerThread
    fun endpoint(owner: SshOwner): HostEndpoint?

    /**
     * What to offer for an open that ended with no user name for [host]; [registered] is the
     * registration the open used, when there was one.
     */
    @WorkerThread
    fun userName(
        host: String,
        registered: Registered?,
    ): UserNameProposal

    /** Puts `User` [user] into the host's block, as [offer] read it. */
    @WorkerThread
    fun writeUser(
        offer: UserNameProposal.Offer,
        user: String,
    )

    /** Releases [owner]: its attempts stop. */
    @WorkerThread
    fun release(owner: SshOwner)

    /** Whether the app is in the foreground now, as the connections take attempts. */
    fun foreground(): Boolean
}

/**
 * The connection check of a host page: one SFTP open of the host, closed as soon as it opened,
 * so only the result stays ([CheckState]). It is the page's owner ([ScreenOwner]) and lives as long
 * as the page, also across a recreation of the activity, so a question asked during a check is
 * still answered on the new screen. [end] releases it.
 *
 * After an open, the host's endpoint is read and noted ([HostEndpoints.remember]), so the session
 * lists can tell the host's sessions. A check the app closed in the background opens again once
 * when the app comes back; one closed for want of a network waits for the user, and the band
 * says when a network is back. Notices come on any thread and only change the state or start a
 * check.
 */
class HostCheck(
    private val profileId: String,
    private val line: CheckLine,
    private val endpoints: HostEndpoints,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : ScreenOwner {
    override val kind = OwnerKind.Check

    private val shown = MutableStateFlow(CheckState())

    /** What the page shows now. */
    val state: StateFlow<CheckState> = shown.asStateFlow()

    // Guarded by this.
    private var job: Job? = null
    private var attempt: CheckAttempt? = null
    private var reopen = false
    private var againAfterRun = false
    private var ended = false

    /** Whether a check runs. */
    val running: Boolean get() = synchronized(this) { job?.isActive == true }

    /** Starts a check, unless one runs. */
    fun check() {
        synchronized(this) {
            if (ended || job?.isActive == true) return
            launchLocked()
        }
    }

    /** Starts the check again after the background: now, or when the check that runs has ended. */
    private fun checkAgain() {
        synchronized(this) {
            if (ended) return
            if (job?.isActive == true) againAfterRun = true else launchLocked()
        }
    }

    private fun launchLocked() {
        reopen = false
        againAfterRun = false
        val before = shown.value.row
        shown.update { it.copy(row = CheckRow.Opening, band = null, userName = null) }
        job =
            scope.launch {
                runCheck(before)
                synchronized(this@HostCheck) { if (againAfterRun && !ended) launchLocked() }
            }
    }

    private fun runCheck(before: CheckRow) {
        val open = line.start(this)
        synchronized(this) { attempt = open }
        val watch =
            scope.launch {
                open.status.collect { status ->
                    val row =
                        when (status) {
                            is AttemptStatus.Waiting -> CheckRow.Queued(status.ahead)
                            is AttemptStatus.Held, is AttemptStatus.Running -> CheckRow.Opening
                            is AttemptStatus.Done -> null
                        }
                    if (row != null) shown.update { if (it.row.inProgress) it.copy(row = row) else it }
                }
            }
        val result = open.await()
        watch.cancel()
        synchronized(this) { attempt = null }
        when (result) {
            is OpenResult.Opened -> opened()
            is OpenResult.Failed -> failed(result)
            is OpenResult.Stopped -> stopped(result.reason, before)
        }
    }

    private fun opened() {
        shown.update { it.copy(row = CheckRow.Ok, band = null) }
        line.endpoint(this)?.let { endpoints.remember(profileId, it) }
    }

    private fun failed(result: OpenResult.Failed) {
        val failure = result.failure
        if (failure is OpenFailure.ProfileMissing) {
            shown.update { it.copy(gone = true) }
            return
        }
        if (openFeedback(failure, QUIET_PLACE) == null) {
            // Cancelled or closed by the app: nothing to show but the row.
            shown.update { it.copy(row = CheckRow.Cancelled, band = null) }
            return
        }
        shown.update { it.copy(row = CheckRow.Failed, band = CheckBand.Failure(failure)) }
        val cause = (failure as? OpenFailure.Ssh)?.cause
        if (cause is SshCause.UserRequired) {
            val proposal = line.userName(cause.failure.host, result.registered)
            shown.update { if (it.band == CheckBand.Failure(failure)) it.copy(userName = proposal) else it }
        }
    }

    private fun stopped(
        reason: StopReason,
        before: CheckRow,
    ) {
        when (reason) {
            StopReason.UserCancel, StopReason.PassphraseTimedOut -> {
                shown.update { it.copy(row = CheckRow.Cancelled, band = null) }
            }

            StopReason.Background -> {
                synchronized(this) { reopen = true }
                shown.update { it.copy(row = CheckRow.Closed, band = CheckBand.Background) }
                // The app may have come back before this result was read: its notice found no
                // check to open again, so the check opens again now.
                if (line.foreground()) reopenOn(ReopenReason.Foreground)
            }

            StopReason.NetworkChanged -> {
                shown.update { it.copy(row = CheckRow.Failed, band = CheckBand.NetworkChanged) }
            }

            StopReason.NetworkLost -> {
                shown.update { it.copy(row = CheckRow.Failed, band = CheckBand.NoNetwork(back = false)) }
            }

            // The host is being saved, or its registration changed meanwhile: the check did not
            // come to a result, so the row keeps the one before.
            StopReason.ProfileChanged, StopReason.RegistrationChanged -> {
                shown.update { it.copy(row = before, band = null) }
            }

            StopReason.OwnerGone -> {
                // The page went away: there is nothing to show.
            }
        }
    }

    /** Cancels the check under way. */
    fun cancel() {
        synchronized(this) { attempt }?.cancel()
    }

    /** Cancels the attempt the check waits behind, when it is still [ahead]. */
    fun cancelAhead(ahead: AttemptInfo) {
        synchronized(this) { attempt }?.cancelAhead(ahead)
    }

    /** Closes the band. */
    fun closeBand() {
        shown.update { it.copy(band = null) }
    }

    /** Closes the user name popup without a name. */
    fun closeUserName() {
        shown.update { it.copy(userName = null) }
    }

    /** Writes the user name [user] as [offer] read the configuration, then checks again. */
    fun giveUser(
        offer: UserNameProposal.Offer,
        user: String,
    ) {
        shown.update { it.copy(userName = null) }
        scope.launch {
            try {
                line.writeUser(offer, user)
            } catch (failure: SshFileException) {
                shown.update { it.copy(band = CheckBand.UserNotWritten(failure)) }
                return@launch
            }
            check()
        }
    }

    override fun onNotice(notice: SshNotice) {
        when (notice) {
            is SshNotice.NetworkMissing -> {
                // The connections wait a while for a network before they stop the attempt.
                shown.update { if (it.row.inProgress) it.copy(band = CheckBand.NoNetworkWaiting) else it }
            }

            is SshNotice.CanReopen -> {
                reopenOn(notice.reason)
            }

            is SshNotice.Closed -> {
                // The check holds no handle: a closing of the app's own stops its attempt, and
                // the attempt says why.
            }
        }
    }

    private fun reopenOn(reason: ReopenReason) {
        when (reason) {
            ReopenReason.Foreground -> {
                val again = synchronized(this) { reopen.also { reopen = false } }
                if (again) checkAgain()
            }

            ReopenReason.NetworkAppeared, ReopenReason.NetworkReturned -> {
                val closed = CheckBand.NoNetwork(back = false)
                shown.update {
                    when {
                        it.band == closed -> it.copy(band = CheckBand.NoNetwork(back = true))

                        // A network came back in time: the check goes on, with no band.
                        it.row.inProgress && it.band == CheckBand.NoNetworkWaiting -> it.copy(band = null)

                        else -> it
                    }
                }
            }

            ReopenReason.NetworkSettled -> {
                // The band of a changed network already offers Reconnect.
            }
        }
    }

    /** Ends the check: its attempt stops, and it starts none again. Call it off the main thread. */
    @WorkerThread
    fun end() {
        synchronized(this) {
            ended = true
            reopen = false
            againAfterRun = false
        }
        line.release(this)
        scope.cancel()
    }

    private companion object {
        // Only to tell whether a failure shows anything; its words are made where it is shown.
        val QUIET_PLACE = FeedbackPlace("", 0) { FeedbackAction.TryAgain }
    }
}

/** Whether the row stands for a check under way. */
val CheckRow.inProgress: Boolean get() = this == CheckRow.Opening || this is CheckRow.Queued

/**
 * The check of the profile [profileId] through the app's connections. An opened SFTP session is
 * closed at once. The user name offer reads the configuration around a reading of the failed
 * open's registration, which counts only while that registration is still the profile's.
 */
class AppCheckLine(
    private val net: AppNet,
    private val profileId: String,
) : CheckLine {
    override fun start(owner: SshOwner): CheckAttempt {
        val open = net.connections.openSftp(owner, profileId)
        return object : CheckAttempt {
            override val status = open.status

            override fun cancel() = open.cancel()

            override fun cancelAhead(ahead: AttemptInfo) = open.cancelAhead(ahead)

            override fun await(): OpenResult<Unit> =
                when (val result = open.await()) {
                    is OpenResult.Opened -> {
                        result.value.close()
                        OpenResult.Opened(Unit)
                    }

                    is OpenResult.Failed -> {
                        result
                    }

                    is OpenResult.Stopped -> {
                        result
                    }
                }
        }
    }

    override fun endpoint(owner: SshOwner): HostEndpoint? {
        val read = SshDiagnosis.of(net.connections).run(owner, profileId, SshPurposeInput.Sftp)
        val resolved = (read as? SshDiagnosis.Result.ForTarget)?.record?.target?.resolved ?: return null
        return HostEndpoint(resolved.hostname, resolved.port.toInt(), resolved.user)
    }

    override fun userName(
        host: String,
        registered: Registered?,
    ): UserNameProposal {
        val connections = net.connections
        return try {
            val alias = net.profiles.get(profileId)?.alias ?: return noOffer(host)
            val before = net.sshFolder.readConfig()
            // The reading counts only while the failed open's registration is the profile's, before and after it.
            val record =
                registered?.let { used ->
                    if (!connections.isCurrent(profileId, used)) return@let null
                    val read = connections.inspect(used.alias, SshPurposeInput.Sftp)
                    read.takeIf { connections.isCurrent(profileId, used) }
                }
            val after = net.sshFolder.readConfig()
            UserNameProposal.decide(alias, host, before, record, after)
        } catch (_: SshFileException) {
            noOffer(host)
        } catch (_: SshProfileException) {
            noOffer(host)
        }
    }

    private fun noOffer(host: String) = UserNameProposal.EditConfig(host, UserNameProposal.Reason.NoDiagnosis)

    override fun writeUser(
        offer: UserNameProposal.Offer,
        user: String,
    ) {
        offer.write(net.sshFolder, user)
    }

    override fun release(owner: SshOwner) = net.connections.release(owner)

    override fun foreground() = net.connections.inForeground
}
