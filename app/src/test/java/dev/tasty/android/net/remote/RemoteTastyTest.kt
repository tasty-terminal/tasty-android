package dev.tasty.android.net.remote

import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.ReopenReason
import dev.tasty.android.net.RequestPort
import dev.tasty.android.net.SshCause
import dev.tasty.android.net.SshNotice
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.StopReason
import dev.tasty.android.net.sshCause
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.DiscoveryFailureKind
import uniffi.tasty_net.HandshakeFailure
import uniffi.tasty_net.Rejection
import uniffi.tasty_net.TooOld
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The link to one remote Tasty over a fake opener: when it opens, what each open's end becomes in
 * its state, and that every channel it was given is ended once, by the overview or by the link.
 */
class RemoteTastyTest {
    private val harness = OverviewHarness()
    private val log = CopyOnWriteArrayList<String>()

    @After
    fun tearDown() = harness.close()

    /** A channel that answers every call with [R3_REPLY]. */
    private inner class Port(
        val name: String,
    ) : RequestPort {
        override fun hasCap(name: String): Boolean = name == RemoteTastyOverview.NET_REQUEST

        override fun call(
            method: String,
            paramsJson: String,
            timeout: Duration,
        ): String = R3_REPLY

        override fun finish() {
            log += "$name finish"
        }

        override fun close() {
            log += "$name close"
        }
    }

    private class Pending(
        private val end: () -> OpenResult<RequestPort>,
    ) : PendingOpen {
        val cancels = AtomicInteger()

        override fun cancel() {
            cancels.incrementAndGet()
        }

        override fun await(): OpenResult<RequestPort> = end()
    }

    /** Gives the queued ends in order; an open with none queued fails the test. */
    private inner class Opener : RequestOpener {
        val ends = LinkedBlockingQueue<() -> OpenResult<RequestPort>>()
        val opens = CopyOnWriteArrayList<Pending>()
        val releases = AtomicInteger()

        @Volatile var owner: SshOwner? = null

        override fun open(
            owner: SshOwner,
            profileId: String,
        ): PendingOpen {
            log += "open $profileId"
            this.owner = owner
            val end = checkNotNull(ends.poll()) { "an open the test did not expect" }
            return Pending(end).also { opens += it }
        }

        override fun release(owner: SshOwner) {
            releases.incrementAndGet()
        }

        fun opened(name: String) = ends.put { OpenResult.Opened(Port(name)) }

        fun failed(failure: HandshakeFailure) = ends.put { OpenResult.Failed(OpenFailure.Ssh(sshCauseOf(failure))) }

        fun stopped(reason: StopReason) = ends.put { OpenResult.Stopped(reason) }

        fun notice(notice: SshNotice) = checkNotNull(owner).onNotice(notice)
    }

    private val opener = Opener()
    private val reregistered = CopyOnWriteArrayList<Pair<String, String>>()

    @Volatile private var keyFailure: Exception? = null

    private val link =
        RemoteTasty(
            profileId = "p1",
            opener = opener,
            keys = { peer, id ->
                keyFailure?.let { throw it }
                reregistered += peer to id
            },
            signals = harness.signals,
            scope = harness.scope,
            io = harness.io,
            makeOverview = { source ->
                RemoteTastyOverview(
                    harness.signals,
                    source,
                    harness.scope,
                    FakeInterpreter(),
                    harness.io,
                    onAppDefect = { harness.defects += it },
                )
            },
        )

    private fun sshCauseOf(failure: HandshakeFailure): SshCause = sshCause(failure)

    private val listed = RemoteTastyState.Connected(OverviewState.Listed(R3_OVERVIEW))

    private fun connected(): RemoteTastyState {
        opener.opened("c1")
        link.connect()
        harness.settle()
        return link.state.value
    }

    private fun opens() = log.count { it.startsWith("open ") }

    private val keyChanged = HandshakeFailure.PeerKeyMismatch("a".repeat(64), "b".repeat(64))

    @Test
    fun nothingOpensBeforeConnectAndAConnectListsTheWorkspaces() {
        harness.settle()
        assertEquals(RemoteTastyState.Idle, link.state.value)
        assertEquals(0, opens())
        assertEquals(listed, connected())
        assertEquals(listOf("open p1"), log.toList())
    }

    @Test
    fun eachProblemIsItsOwnState() {
        val cases =
            listOf(
                HandshakeFailure.PeerTooOld(TooOld.PORT_ONLY_DISCOVERY) to
                    OpenProblem.TooOld(TooOld.PORT_ONLY_DISCOVERY),
                HandshakeFailure.PeerTooOld(TooOld.V1_ACK) to OpenProblem.TooOld(TooOld.V1_ACK),
                keyChanged to OpenProblem.KeyChanged("a".repeat(64), "b".repeat(64)),
                HandshakeFailure.Rejected(Rejection.Domain, "no", OpenProblem.REQUEST_UNSUPPORTED) to
                    OpenProblem.RequestsRefused,
            )
        for ((failure, problem) in cases) {
            assertEquals(problem, OpenProblem.of(OpenFailure.Ssh(sshCauseOf(failure))))
        }
        // Only the code value of a domain refusal tells it; another reason or code is the SSH cause.
        val others =
            listOf(
                HandshakeFailure.Rejected(Rejection.Domain, OpenProblem.REQUEST_UNSUPPORTED, "other"),
                HandshakeFailure.Rejected(Rejection.Busy, "busy", OpenProblem.REQUEST_UNSUPPORTED),
                HandshakeFailure.Discovery(DiscoveryFailureKind.REMOTE_INSTANCE_NOT_RUNNING, 2, null),
                HandshakeFailure.SignatureInvalid(),
            )
        for (failure in others) {
            val cause = sshCauseOf(failure)
            assertEquals(OpenProblem.Ssh(cause), OpenProblem.of(OpenFailure.Ssh(cause)))
        }
        assertEquals(OpenProblem.Other(OpenFailure.ProfileMissing), OpenProblem.of(OpenFailure.ProfileMissing))

        opener.failed(HandshakeFailure.Rejected(Rejection.Domain, "no", OpenProblem.REQUEST_UNSUPPORTED))
        link.connect()
        harness.settle()
        assertEquals(RemoteTastyState.OpenFailed(OpenProblem.RequestsRefused), link.state.value)
    }

    @Test
    fun aTastyTooOldIsNotOpenedAgainOnItsOwn() {
        assertEquals(listed, connected())
        // The overview asks again after the background, and the remote is too old now.
        opener.failed(HandshakeFailure.PeerTooOld(TooOld.V1_ACK))
        harness.signals.send(false)
        harness.signals.send(true)
        harness.settle()
        val tooOld = RemoteTastyState.OpenFailed(OpenProblem.TooOld(TooOld.V1_ACK))
        assertEquals(tooOld, link.state.value)
        assertEquals(2, opens())

        // Neither the foreground, the network nor a refresh opens it again.
        harness.signals.send(false)
        harness.signals.send(true)
        for (reason in ReopenReason.entries) opener.notice(SshNotice.CanReopen(reason))
        link.refresh()
        harness.settle()
        assertEquals(tooOld, link.state.value)
        assertEquals(2, opens())

        // The user's connect does.
        opener.opened("c2")
        link.connect()
        harness.settle()
        assertEquals(listed, link.state.value)
        assertEquals(3, opens())
    }

    @Test
    fun aChangedKeyWaitsForTheUserAndTheAcceptedIdIsRecordedBeforeTheOpen() {
        opener.failed(keyChanged)
        link.connect()
        harness.settle()
        val changed = RemoteTastyState.OpenFailed(OpenProblem.KeyChanged("a".repeat(64), "b".repeat(64)))
        assertEquals(changed, link.state.value)
        for (reason in ReopenReason.entries) opener.notice(SshNotice.CanReopen(reason))
        // Another ID than the one shown is not taken.
        link.acceptNewKey("c".repeat(64))
        harness.settle()
        assertEquals(changed, link.state.value)
        assertEquals(1, opens())
        assertTrue(reregistered.isEmpty())

        opener.opened("c1")
        link.acceptNewKey("b".repeat(64))
        harness.settle()
        assertEquals(listOf("p1" to "b".repeat(64)), reregistered.toList())
        assertEquals(listed, link.state.value)
        assertEquals(2, opens())
    }

    @Test
    fun aRecordThatCannotBeWrittenIsShownAndNothingOpens() {
        opener.failed(keyChanged)
        link.connect()
        harness.settle()
        val failure = IllegalStateException("disk")
        keyFailure = failure
        link.acceptNewKey("b".repeat(64))
        harness.settle()
        assertEquals(RemoteTastyState.OpenFailed(OpenProblem.KeyNotRecorded(failure)), link.state.value)
        assertEquals(1, opens())
    }

    @Test
    fun anOpenStoppedBeforeAChannelWasGivenOpensAgainInTheForeground() {
        opener.stopped(StopReason.Background)
        link.connect()
        harness.settle()
        assertEquals(RemoteTastyState.OpenStopped(StopReason.Background), link.state.value)
        opener.opened("c1")
        opener.notice(SshNotice.CanReopen(ReopenReason.Foreground))
        harness.settle()
        assertEquals(listed, link.state.value)
        // Once a channel was given, the foreground is the overview's to reopen: the notice opens nothing.
        opener.notice(SshNotice.CanReopen(ReopenReason.Foreground))
        opener.notice(SshNotice.CanReopen(ReopenReason.NetworkReturned))
        harness.settle()
        assertEquals(2, opens())
    }

    @Test
    fun aNewNetworkOpensAgainAndTheOldChannelIsEnded() {
        assertEquals(listed, connected())
        opener.opened("c2")
        opener.notice(SshNotice.CanReopen(ReopenReason.NetworkSettled))
        harness.settle()
        assertEquals(listed, link.state.value)
        assertEquals(2, opens())
        assertEquals(listOf("c1 finish", "c1 close"), log.filter { it.startsWith("c1") })
        assertTrue(log.none { it.startsWith("c2") })
    }

    @Test
    fun aLostNetworkEndsTheChannelAndItsReturnOrARefreshOpensAgain() {
        assertEquals(listed, connected())
        opener.notice(SshNotice.NetworkMissing)
        harness.settle()
        assertEquals(RemoteTastyState.NoNetwork, link.state.value)
        assertEquals(listOf("c1 finish", "c1 close"), log.filter { it.startsWith("c1") })

        opener.opened("c2")
        opener.notice(SshNotice.CanReopen(ReopenReason.NetworkReturned))
        harness.settle()
        assertEquals(listed, link.state.value)
        assertEquals(2, opens())

        // Lost again, and the user refreshes: with no channel to read through, it opens.
        opener.notice(SshNotice.NetworkMissing)
        harness.settle()
        assertEquals(RemoteTastyState.NoNetwork, link.state.value)
        assertEquals(listOf("c2 finish", "c2 close"), log.filter { it.startsWith("c2") })
        opener.opened("c3")
        link.refresh()
        harness.settle()
        assertEquals(listed, link.state.value)
        assertEquals(3, opens())
        assertTrue(log.none { it.startsWith("c3") })
    }

    @Test
    fun aReturnRefusedBeforeTheConnectionsTookItOpensOnTheirForegroundNotice() {
        assertEquals(listed, connected())
        // The overview follows the return before the connections take attempts again: refused.
        opener.stopped(StopReason.Background)
        harness.signals.send(false)
        harness.signals.send(true)
        harness.settle()
        assertEquals(RemoteTastyState.OpenStopped(StopReason.Background), link.state.value)
        assertEquals(2, opens())
        assertEquals(listOf("c1 finish", "c1 close"), log.filter { it.startsWith("c1") })

        // The connections take attempts, then tell the foreground.
        opener.opened("c2")
        opener.notice(SshNotice.CanReopen(ReopenReason.Foreground))
        harness.settle()
        assertEquals(listed, link.state.value)
        assertEquals(3, opens())
    }

    @Test
    fun aReturnRefusedWhileTheForegroundNoticeCameOpensAgainAtOnce() {
        assertEquals(listed, connected())
        val inOpen = CountDownLatch(1)
        val go = CountDownLatch(1)
        opener.ends.put {
            inOpen.countDown()
            check(go.await(5, TimeUnit.SECONDS))
            OpenResult.Stopped(StopReason.Background)
        }
        harness.signals.send(false)
        harness.signals.send(true)
        check(inOpen.await(5, TimeUnit.SECONDS))
        // The notice comes while the refused open is still ending; it opens nothing by itself.
        opener.opened("c2")
        opener.notice(SshNotice.CanReopen(ReopenReason.Foreground))
        assertEquals(2, opens())
        go.countDown()
        harness.settle()
        assertEquals(listed, link.state.value)
        assertEquals(3, opens())
    }

    @Test
    fun aChannelOfAnOpenReplacedMeanwhileIsEndedUnused() {
        val inOpen = CountDownLatch(1)
        val go = CountDownLatch(1)
        opener.ends.put {
            inOpen.countDown()
            check(go.await(5, TimeUnit.SECONDS))
            OpenResult.Opened(Port("old"))
        }
        link.connect()
        check(inOpen.await(5, TimeUnit.SECONDS))
        opener.opened("new")
        // Queued behind the first open on the one work thread.
        link.connect()
        val first = opener.opens.single()
        assertEquals(1, first.cancels.get())
        go.countDown()
        harness.settle()
        assertEquals(listed, link.state.value)
        assertEquals(listOf("old finish", "old close"), log.filter { it.startsWith("old") })
        assertTrue(log.none { it.startsWith("new") })
    }

    @Test
    fun closeStopsTheOpenEndsItsChannelAndReleasesTheOwner() {
        val inOpen = CountDownLatch(1)
        val go = CountDownLatch(1)
        opener.ends.put {
            inOpen.countDown()
            check(go.await(5, TimeUnit.SECONDS))
            OpenResult.Opened(Port("late"))
        }
        link.connect()
        check(inOpen.await(5, TimeUnit.SECONDS))
        link.close()
        val first = opener.opens.single()
        assertEquals(1, first.cancels.get())
        go.countDown()
        harness.settle()
        assertEquals(listOf("late finish", "late close"), log.filter { it.startsWith("late") })
        assertEquals(1, opener.releases.get())
        // Nothing opens after it.
        link.connect()
        link.refresh()
        harness.settle()
        assertEquals(1, opens())
    }

    @Test
    fun theOverviewsChannelIsEndedWhenTheLinkCloses() {
        assertEquals(listed, connected())
        link.close()
        harness.settle()
        assertEquals(listOf("c1 finish", "c1 close"), log.filter { it.startsWith("c1") })
        assertEquals(
            RemoteTastyState.Connected(OverviewState.Closed(ClosedCause.RepositoryClosed)),
            link.state.value,
        )
    }
}
