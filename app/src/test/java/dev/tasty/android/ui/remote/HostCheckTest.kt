package dev.tasty.android.ui.remote

import dev.tasty.android.core.SshConfigRead
import dev.tasty.android.core.SshFileException
import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.AttemptStatus
import dev.tasty.android.net.HostEndpoint
import dev.tasty.android.net.HostEndpoints
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.Registered
import dev.tasty.android.net.ReopenReason
import dev.tasty.android.net.SshCause
import dev.tasty.android.net.SshNotice
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.StopReason
import dev.tasty.android.net.UserNameProposal
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SshFailure
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The rules of the connection check of a host page, with a fake line in place of the connections. */
class HostCheckTest {
    private inner class Open : CheckAttempt {
        override val status = MutableStateFlow<AttemptStatus>(AttemptStatus.Waiting(null))
        val result = CompletableFuture<OpenResult<Unit>>()
        val cancelled = CopyOnWriteArrayList<String>()

        override fun cancel() {
            cancelled += "self"
        }

        override fun cancelAhead(ahead: AttemptInfo) {
            cancelled += "ahead ${ahead.number}"
        }

        override fun await(): OpenResult<Unit> = result.get(5, TimeUnit.SECONDS)
    }

    private inner class Line : CheckLine {
        val opens = LinkedBlockingQueue<Open>()
        val released = CopyOnWriteArrayList<SshOwner>()
        val written = CopyOnWriteArrayList<String>()
        var endpoint: HostEndpoint? = HostEndpoint("box.example", 22, "dev")
        var proposal: UserNameProposal = UserNameProposal.EditConfig("box", UserNameProposal.Reason.NoTarget)
        var writeFailure: SshFileException? = null

        override fun start(owner: SshOwner): CheckAttempt = Open().also { opens += it }

        override fun endpoint(owner: SshOwner) = endpoint

        override fun userName(
            host: String,
            registered: Registered?,
        ) = proposal

        override fun writeUser(
            offer: UserNameProposal.Offer,
            user: String,
        ) {
            writeFailure?.let { throw it }
            written += user
        }

        override fun release(owner: SshOwner) {
            released += owner
        }

        @Volatile var foreground = false

        // Runs when the check asks whether the app is in the foreground, before the answer.
        @Volatile var onForegroundAsked: (() -> Unit)? = null

        override fun foreground(): Boolean {
            onForegroundAsked?.invoke()
            return foreground
        }
    }

    private val line = Line()
    private val endpoints = HostEndpoints()
    private val hostCheck = HostCheck("p1", line, endpoints)

    @After
    fun end() = hostCheck.end()

    private fun waitFor(what: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!what()) {
            check(System.nanoTime() < until) { "timed out; state ${hostCheck.state.value}" }
            Thread.sleep(5)
        }
    }

    /** Starts a check and gives back its open once it began. */
    private fun start(): Open {
        hostCheck.check()
        return line.opens.poll(5, TimeUnit.SECONDS)!!
    }

    private fun finish(
        open: Open,
        result: OpenResult<Unit>,
    ) {
        open.result.complete(result)
        waitFor { !hostCheck.running }
    }

    @Test
    fun anOpenedCheckLeavesTheResultAndNotesTheEndpoint() {
        val open = start()
        waitFor { hostCheck.state.value.row == CheckRow.Queued(null) }
        open.status.value = AttemptStatus.Running
        waitFor { hostCheck.state.value.row == CheckRow.Opening }
        finish(open, OpenResult.Opened(Unit))
        assertEquals(CheckState(row = CheckRow.Ok), hostCheck.state.value)
        assertEquals(mapOf("p1" to HostEndpoint("box.example", 22, "dev")), endpoints.all.value)
    }

    @Test
    fun aCheckInLineShowsTheAttemptAheadAndCanCancelIt() {
        val open = start()
        val ahead = AttemptInfo(7, {}, "p2")
        open.status.value = AttemptStatus.Waiting(ahead)
        waitFor { hostCheck.state.value.row == CheckRow.Queued(ahead) }
        hostCheck.cancelAhead(ahead)
        open.status.value = AttemptStatus.Running
        waitFor { hostCheck.state.value.row == CheckRow.Opening }
        hostCheck.cancel()
        assertEquals(listOf("ahead 7", "self"), open.cancelled)
        finish(open, OpenResult.Stopped(StopReason.UserCancel))
        assertEquals(CheckState(row = CheckRow.Cancelled), hostCheck.state.value)
    }

    @Test
    fun aFailureShowsItsBandAndAQuietOneOnlyTheRow() {
        val refused = OpenFailure.Sftp(SftpFailure.PermissionDenied())
        finish(start(), OpenResult.Failed(refused))
        assertEquals(CheckState(row = CheckRow.Failed, band = CheckBand.Failure(refused)), hostCheck.state.value)
        finish(start(), OpenResult.Failed(OpenFailure.Ssh(SshCause.Cancelled)))
        assertEquals(CheckState(row = CheckRow.Cancelled), hostCheck.state.value)
    }

    @Test
    fun aHostDeletedWhileItOpenedIsGone() {
        finish(start(), OpenResult.Failed(OpenFailure.ProfileMissing))
        assertTrue(hostCheck.state.value.gone)
    }

    @Test
    fun noUserNameLeadsToTheUserNamePopup() {
        val failure = OpenFailure.Ssh(SshCause.UserRequired(SshFailure.UserRequired("box")))
        finish(start(), OpenResult.Failed(failure))
        waitFor { hostCheck.state.value.userName != null }
        assertEquals(CheckBand.Failure(failure), hostCheck.state.value.band)
        assertEquals(line.proposal, hostCheck.state.value.userName)
        hostCheck.closeUserName()
        assertNull(hostCheck.state.value.userName)
    }

    @Test
    fun aGivenUserNameIsWrittenAndTheHostCheckedAgain() {
        val offer = UserNameProposal.Offer("box", "box", SshConfigRead(ByteArray(0), 1uL))
        hostCheck.giveUser(offer, "dev")
        val open = line.opens.poll(5, TimeUnit.SECONDS)!!
        assertEquals(listOf("dev"), line.written)
        finish(open, OpenResult.Opened(Unit))
        line.writeFailure = SshFileException.Changed("changed")
        hostCheck.giveUser(offer, "dev")
        waitFor { hostCheck.state.value.band != null }
        assertEquals(CheckBand.UserNotWritten(line.writeFailure!!), hostCheck.state.value.band)
        assertTrue(line.opens.isEmpty())
    }

    @Test
    fun aCheckClosedInTheBackgroundOpensAgainOnceOnReturn() {
        finish(start(), OpenResult.Stopped(StopReason.Background))
        assertEquals(CheckState(row = CheckRow.Closed, band = CheckBand.Background), hostCheck.state.value)
        hostCheck.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        val again = line.opens.poll(5, TimeUnit.SECONDS)!!
        finish(again, OpenResult.Opened(Unit))
        hostCheck.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        assertNull(line.opens.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aReturnToldBeforeTheBackgroundResultStillOpensAgainOnce() {
        val open = start()
        // The app went to the background and came back before the check read its result.
        hostCheck.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        line.foreground = true
        open.result.complete(OpenResult.Stopped(StopReason.Background))
        val again = line.opens.poll(5, TimeUnit.SECONDS)!!
        finish(again, OpenResult.Opened(Unit))
        assertEquals(CheckState(row = CheckRow.Ok), hostCheck.state.value)
        hostCheck.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        assertNull(line.opens.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aReturnWhileTheStoppedCheckStillEndsOpensAgainAfterIt() {
        val open = start()
        // The notice comes after the check noted the background, while its run has not ended.
        line.onForegroundAsked = {
            line.onForegroundAsked = null
            hostCheck.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        }
        open.result.complete(OpenResult.Stopped(StopReason.Background))
        val again = line.opens.poll(5, TimeUnit.SECONDS)!!
        finish(again, OpenResult.Opened(Unit))
        assertEquals(CheckState(row = CheckRow.Ok), hostCheck.state.value)
        assertNull(line.opens.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aComingBackDoesNotOpenAfterAnotherEnd() {
        finish(start(), OpenResult.Stopped(StopReason.NetworkChanged))
        assertEquals(CheckState(row = CheckRow.Failed, band = CheckBand.NetworkChanged), hostCheck.state.value)
        hostCheck.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        assertNull(line.opens.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aMissingNetworkWaitsThenSaysWhenOneIsBack() {
        val open = start()
        hostCheck.onNotice(SshNotice.NetworkMissing)
        assertEquals(CheckBand.NoNetworkWaiting, hostCheck.state.value.band)
        finish(open, OpenResult.Stopped(StopReason.NetworkLost))
        assertEquals(CheckBand.NoNetwork(back = false), hostCheck.state.value.band)
        hostCheck.onNotice(SshNotice.CanReopen(ReopenReason.NetworkReturned))
        assertEquals(CheckBand.NoNetwork(back = true), hostCheck.state.value.band)
        // Nothing opens by itself: Reconnect is the user's.
        assertNull(line.opens.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aNetworkBackInTimeTakesTheWaitingBandAway() {
        for (reason in listOf(ReopenReason.NetworkReturned, ReopenReason.NetworkAppeared)) {
            val open = start()
            hostCheck.onNotice(SshNotice.NetworkMissing)
            assertEquals(CheckBand.NoNetworkWaiting, hostCheck.state.value.band)
            hostCheck.onNotice(SshNotice.CanReopen(reason))
            assertNull(hostCheck.state.value.band)
            assertTrue(hostCheck.state.value.row.inProgress)
            finish(open, OpenResult.Opened(Unit))
            assertEquals(CheckState(row = CheckRow.Ok), hostCheck.state.value)
        }
    }

    @Test
    fun aMissingNetworkAfterTheCheckShowsNothing() {
        finish(start(), OpenResult.Opened(Unit))
        hostCheck.onNotice(SshNotice.NetworkMissing)
        assertEquals(CheckState(row = CheckRow.Ok), hostCheck.state.value)
    }

    @Test
    fun aCheckStoppedByASaveKeepsTheRowBefore() {
        finish(start(), OpenResult.Opened(Unit))
        finish(start(), OpenResult.Stopped(StopReason.ProfileChanged))
        assertEquals(CheckState(row = CheckRow.Ok), hostCheck.state.value)
    }

    @Test
    fun aSecondCheckWhileOneRunsStartsNothing() {
        val open = start()
        hostCheck.check()
        assertNull(line.opens.poll(100, TimeUnit.MILLISECONDS))
        finish(open, OpenResult.Opened(Unit))
    }

    @Test
    fun anEndedCheckReleasesItsOwnerAndStartsNoMore() {
        hostCheck.end()
        assertEquals(listOf<SshOwner>(hostCheck), line.released)
        hostCheck.check()
        assertNull(line.opens.poll(100, TimeUnit.MILLISECONDS))
        assertFalse(hostCheck.running)
    }

    @Test
    fun theCheckNamesItsScreen() {
        assertEquals(OwnerKind.Check, ownerKind(AttemptInfo(1, hostCheck, "p1")))
        assertNull(ownerKind(AttemptInfo(1, {}, "p1")))
    }
}
