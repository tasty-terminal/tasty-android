package dev.tasty.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.DiscoveryFailureKind
import uniffi.tasty_net.EffectiveTargetRecord
import uniffi.tasty_net.ExecFailure
import uniffi.tasty_net.ExecStreamKind
import uniffi.tasty_net.HandshakeFailure
import uniffi.tasty_net.HostKeyReasonKind
import uniffi.tasty_net.P2pClose
import uniffi.tasty_net.P2pConnectFailure
import uniffi.tasty_net.P2pFailureKind
import uniffi.tasty_net.RefusalRecord
import uniffi.tasty_net.Rejection
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SshBackendKindRecord
import uniffi.tasty_net.SshFailure
import uniffi.tasty_net.TooOld
import uniffi.tasty_net.TunnelFailure
import uniffi.tasty_net.UnavailableReasonKind
import java.time.Duration
import kotlin.reflect.KClass

/**
 * The SSH cause of each library failure, built without the native library. The values'
 * `toString` calls the library, so the checks compare class names and identities only.
 */
class SshCauseTest {
    private val authFailed = SshFailure.AuthFailed("me", "box", listOf("publickey"), emptyList())
    private val hostKeyUnknown = SshFailure.HostKey("box", "ssh-ed25519", HostKeyReasonKind.Unknown)
    private val userRequired = SshFailure.UserRequired("box")

    /** One value of each [SshFailure] variant and the cause it gives. */
    private val sshCases: List<Pair<SshFailure, KClass<out SshCause>>> =
        listOf(
            SshFailure.NotFound(listOf("/x/ssh/config")) to SshCause.SshConfigProblem::class,
            SshFailure.BackendUnavailable(SshBackendKindRecord.SYSTEM, UnavailableReasonKind.MemoryKey) to
                SshCause.AppError::class,
            SshFailure.TargetUnresolved("tunnel", "no host") to SshCause.SshConfigProblem::class,
            SshFailure.ConfigRefused(RefusalRecord("unsupported", "Match", "config:3", "refused"), emptyList()) to
                SshCause.SshConfigProblem::class,
            userRequired to SshCause.UserRequired::class,
            SshFailure.Connect("box", 22u, "refused") to SshCause.ConnectFailed::class,
            SshFailure.TimedOut("box", Duration.ofSeconds(10)) to SshCause.ConnectFailed::class,
            hostKeyUnknown to SshCause.HostKeyUnknown::class,
            authFailed to SshCause.AuthFailed::class,
            SshFailure.Session("lost") to SshCause.SessionRequestFailed::class,
            SshFailure.LocalNetworkDenied("box") to SshCause.LocalNetworkDenied::class,
            SshFailure.LocalNetworkBlocked("box", "192.168.0.2") to SshCause.LocalNetworkBlocked::class,
            SshFailure.Other("other") to SshCause.ConnectFailed::class,
        )

    /** One value of each [HostKeyReasonKind] variant and the cause a host key failure with it gives. */
    private val hostKeyCases: List<Pair<HostKeyReasonKind, KClass<out SshCause>>> =
        listOf(
            HostKeyReasonKind.Changed("known_hosts", 3u) to SshCause.HostKeyRefused::class,
            HostKeyReasonKind.Revoked("revoked", null) to SshCause.HostKeyRefused::class,
            HostKeyReasonKind.Unknown to SshCause.HostKeyUnknown::class,
            HostKeyReasonKind.RevokedListUnreadable("revoked") to SshCause.HostKeyRefused::class,
            HostKeyReasonKind.RsaTooSmall(1024u, 2048u) to SshCause.HostKeyRefused::class,
            HostKeyReasonKind.Other("other") to SshCause.HostKeyRefused::class,
        )

    /** One value of each [TunnelFailure] variant and its cause. */
    private val tunnelCases: List<Pair<TunnelFailure, KClass<out SshCause>>> =
        listOf(
            TunnelFailure.LocalPort("in use") to SshCause.TunnelFailed::class,
            TunnelFailure.ReadyTimeout(40000u, Duration.ofSeconds(5)) to SshCause.TunnelFailed::class,
            TunnelFailure.Ssh(authFailed) to SshCause.AuthFailed::class,
            TunnelFailure.Other("other") to SshCause.TunnelFailed::class,
        )

    /** Each [DiscoveryFailureKind] without an SSH cause and its cause. */
    private val discoveryCases: List<Pair<DiscoveryFailureKind, KClass<out SshCause>>> =
        listOf(
            DiscoveryFailureKind.SSH_CONNECTION_FAILED to SshCause.DiscoveryConnectFailed::class,
            DiscoveryFailureKind.REMOTE_INSTANCE_NOT_RUNNING to SshCause.RemoteNotRunning::class,
            DiscoveryFailureKind.REMOTE_INSTANCE_EXITED to SshCause.RemoteExited::class,
            DiscoveryFailureKind.PORT_PARSE_FAILED to SshCause.RemoteAnswerUnreadable::class,
            DiscoveryFailureKind.TIMED_OUT to SshCause.DiscoveryTimedOut::class,
            DiscoveryFailureKind.CANCELLED to SshCause.Cancelled::class,
        )

    private fun target(host: String) = EffectiveTargetRecord(host, 22u, "me", "")

    /** One value of each [HandshakeFailure] variant and its cause. */
    private val handshakeCases: List<Pair<HandshakeFailure, KClass<out SshCause>>> =
        listOf(
            HandshakeFailure.Rejected(Rejection.Busy, "busy", null) to SshCause.PeerRejected::class,
            HandshakeFailure.Refused(Rejection.Malformed) to SshCause.PeerUnverified::class,
            HandshakeFailure.PeerTooOld(TooOld.V1_ACK) to SshCause.PeerUnverified::class,
            HandshakeFailure.SignatureInvalid() to SshCause.PeerUnverified::class,
            HandshakeFailure.SelfAttach() to SshCause.PeerUnverified::class,
            HandshakeFailure.PeerKeyMismatch("a", "b") to SshCause.PeerUnverified::class,
            HandshakeFailure.PeerMismatch() to SshCause.PeerUnverified::class,
            HandshakeFailure.Protocol("bad frame") to SshCause.PeerBrokeProtocol::class,
            HandshakeFailure.TimedOut() to SshCause.ConnectFailed::class,
            HandshakeFailure.Cancelled() to SshCause.Cancelled::class,
            HandshakeFailure.PeerClosed() to SshCause.ConnectFailed::class,
            HandshakeFailure.InvalidTimeouts() to SshCause.AppError::class,
            HandshakeFailure.MessageTooLong() to SshCause.AppError::class,
            HandshakeFailure.Closed(P2pClose.NotPaired) to SshCause.ConnectFailed::class,
            HandshakeFailure.NoCredential() to SshCause.AppError::class,
            HandshakeFailure.NotBulkCapable() to SshCause.AppError::class,
            HandshakeFailure.ParentEnded() to SshCause.AppError::class,
            HandshakeFailure.Store("disk") to SshCause.AppError::class,
            HandshakeFailure.ConnectIo("reset") to SshCause.ConnectFailed::class,
            HandshakeFailure.P2pConnect(P2pConnectFailure.Disabled, "off") to SshCause.ConnectFailed::class,
            HandshakeFailure.P2pTimedOut() to SshCause.ConnectFailed::class,
            HandshakeFailure.P2pIo("io") to SshCause.ConnectFailed::class,
            HandshakeFailure.P2pUnavailable(P2pFailureKind.DISABLED, "off") to SshCause.ConnectFailed::class,
            HandshakeFailure.NoPath() to SshCause.ConnectFailed::class,
            HandshakeFailure.InvalidDeviceId("id") to SshCause.AppError::class,
            HandshakeFailure.AlreadyClosed() to SshCause.AppError::class,
            HandshakeFailure.Io("io") to SshCause.ConnectFailed::class,
            HandshakeFailure.UnknownSshTarget("box") to SshCause.AppError::class,
            HandshakeFailure.NoPortDiscovery("box") to SshCause.AppError::class,
            HandshakeFailure.NoSshSetup() to SshCause.AppError::class,
            HandshakeFailure.Discovery(DiscoveryFailureKind.SSH_CONNECTION_FAILED, null, authFailed) to
                SshCause.AuthFailed::class,
            HandshakeFailure.Tunnel(TunnelFailure.LocalPort("in use")) to SshCause.TunnelFailed::class,
            HandshakeFailure.Ssh(userRequired) to SshCause.UserRequired::class,
            HandshakeFailure.TargetMismatch(target("a"), target("b")) to SshCause.TargetMismatch::class,
            HandshakeFailure.RemoteListenerAbsent(7000u) to SshCause.RemoteNotListening::class,
            HandshakeFailure.ChannelOpenRefused(1u) to SshCause.ChannelRefused::class,
            HandshakeFailure.Other("other") to SshCause.ConnectFailed::class,
        )

    private val execCases: List<Pair<ExecFailure, KClass<out SshCause>?>> =
        listOf(
            ExecFailure.EmptyCommand() to null,
            ExecFailure.Ssh(authFailed) to SshCause.AuthFailed::class,
            ExecFailure.OutputLimitExceeded(ExecStreamKind.STDOUT) to null,
            ExecFailure.TimedOut() to null,
            ExecFailure.Cancelled() to null,
            ExecFailure.ChannelTimeout(Duration.ofSeconds(30)) to null,
            ExecFailure.StdinClosed("closed") to null,
            ExecFailure.UnknownSshTarget("box") to null,
            ExecFailure.NoSshSetup() to null,
            ExecFailure.AlreadyClosed() to null,
            ExecFailure.Other("other") to null,
        )

    private val sftpCases: List<Pair<SftpFailure, KClass<out SshCause>?>> =
        listOf(
            SftpFailure.PermissionDenied() to null,
            SftpFailure.NotFound() to null,
            SftpFailure.SubsystemUnavailable() to null,
            SftpFailure.EndedBeforeSftp(null, "") to null,
            SftpFailure.SessionLost() to null,
            SftpFailure.Timeout() to null,
            SftpFailure.ChannelTimeout(Duration.ofSeconds(30)) to null,
            SftpFailure.Cancelled() to null,
            SftpFailure.Ssh(hostKeyUnknown) to SshCause.HostKeyUnknown::class,
            SftpFailure.Other(null, "other") to null,
            SftpFailure.UnknownSshTarget("box") to null,
            SftpFailure.NoSshSetup() to null,
            SftpFailure.AlreadyClosed() to null,
        )

    /** The names of the variant classes nested in [type], from the bindings. */
    private fun variants(type: Class<*>): Set<String> =
        type.declaredClasses
            .filter { it != type && type.isAssignableFrom(it) }
            .map { it.simpleName }
            .toSet()

    /** The variant class name of [value]. */
    private fun variantOf(value: Any): String = value.javaClass.simpleName

    /** Every variant of [type] has exactly one case, and the counts are the table's. */
    private fun checkCovers(
        type: Class<*>,
        values: List<Any>,
        count: Int,
    ) {
        val names = values.map(::variantOf)
        assertEquals(type.simpleName, names.size, names.toSet().size)
        assertEquals(type.simpleName, variants(type), names.toSet())
        assertEquals(type.simpleName, count, names.size)
    }

    private fun name(cause: SshCause?): String? = cause?.javaClass?.simpleName

    private fun check(
        label: String,
        cause: SshCause?,
        expected: KClass<out SshCause>?,
    ) = assertEquals(label, expected?.java?.simpleName, name(cause))

    @Test
    fun everyVariantOfTheTagIsPlaced() {
        checkCovers(HandshakeFailure::class.java, handshakeCases.map { it.first }, 37)
        checkCovers(SshFailure::class.java, sshCases.map { it.first }, 13)
        checkCovers(TunnelFailure::class.java, tunnelCases.map { it.first }, 4)
        checkCovers(HostKeyReasonKind::class.java, hostKeyCases.map { it.first }, 6)
        assertEquals(DiscoveryFailureKind.entries.toSet(), discoveryCases.map { it.first }.toSet())
        assertEquals(6, discoveryCases.size)
        checkCovers(ExecFailure::class.java, execCases.map { it.first }, 11)
        checkCovers(SftpFailure::class.java, sftpCases.map { it.first }, 13)
    }

    @Test
    fun eachVariantGivesTheCauseOfTheTable() {
        for ((value, expected) in handshakeCases) check(variantOf(value), sshCause(value), expected)
        for ((value, expected) in sshCases) check(variantOf(value), sshCause(value), expected)
        for ((value, expected) in execCases) check(variantOf(value), sshCause(value), expected)
        for ((value, expected) in sftpCases) check(variantOf(value), sshCause(value), expected)
        for ((reason, expected) in hostKeyCases) {
            check(variantOf(reason), sshCause(SshFailure.HostKey("box", "ssh-rsa", reason)), expected)
        }
        for ((value, expected) in tunnelCases) {
            check(variantOf(value), sshCause(HandshakeFailure.Tunnel(value)), expected)
        }
        for ((kind, expected) in discoveryCases) {
            check(kind.name, sshCause(HandshakeFailure.Discovery(kind, 1, null)), expected)
        }
    }

    @Test
    fun anSshCauseIsFoundWhereverItIsNested() {
        val discoveryAuth = HandshakeFailure.Discovery(DiscoveryFailureKind.PORT_PARSE_FAILED, 255, authFailed)
        val discoveryHostKey = HandshakeFailure.Discovery(DiscoveryFailureKind.TIMED_OUT, null, hostKeyUnknown)
        val tunnelAuth = HandshakeFailure.Tunnel(TunnelFailure.Ssh(authFailed))
        val ssh = HandshakeFailure.Ssh(userRequired)
        for (failure in listOf(discoveryAuth, tunnelAuth)) {
            val cause = sshCause(failure)
            assertTrue(cause is SshCause.AuthFailed && cause.failure === authFailed)
        }
        val hostKey = sshCause(discoveryHostKey)
        assertTrue(hostKey is SshCause.HostKeyUnknown && hostKey.failure === hostKeyUnknown)
        val user = sshCause(ssh)
        assertTrue(user is SshCause.UserRequired && user.failure === userRequired)
    }

    @Test
    fun theLocalNetworkFailuresKeepTheirOwnCauses() {
        val denied = SshFailure.LocalNetworkDenied("box.local")
        val blocked = SshFailure.LocalNetworkBlocked("box", "192.168.0.2")
        val viaSftp = sshCause(SftpFailure.Ssh(denied))
        assertTrue(viaSftp is SshCause.LocalNetworkDenied && viaSftp.failure === denied)
        val viaExec = sshCause(ExecFailure.Ssh(blocked))
        assertTrue(viaExec is SshCause.LocalNetworkBlocked && viaExec.failure === blocked)
        val viaTunnel = sshCause(HandshakeFailure.Tunnel(TunnelFailure.Ssh(denied)))
        assertTrue(viaTunnel is SshCause.LocalNetworkDenied)
    }

    @Test
    fun aDiscoveryWithoutAnSshCauseIsToldApartByItsKind() {
        val causes = DiscoveryFailureKind.entries.map { sshCause(HandshakeFailure.Discovery(it, 7, null)) }
        assertEquals(causes.size, causes.map(::name).toSet().size)
        for (kind in listOf(DiscoveryFailureKind.PORT_PARSE_FAILED, DiscoveryFailureKind.TIMED_OUT)) {
            val cause = sshCause(HandshakeFailure.Discovery(kind, null, null))
            assertTrue(kind.name, cause !is SshCause.RemoteNotRunning)
        }
        val exited = sshCause(HandshakeFailure.Discovery(DiscoveryFailureKind.REMOTE_INSTANCE_EXITED, 3, null))
        assertEquals(SshCause.RemoteExited(3), exited)
    }

    @Test
    fun theResultsOfAForceClosedSftpSessionAreClosedNotErrors() {
        assertEquals(SshCause.Closed, sshCauseAfterForceClose(Result.success(ByteArray(4))))
        assertEquals(SshCause.Closed, sshCauseAfterForceClose(Result.failure<Unit>(SftpFailure.AlreadyClosed())))
        assertEquals(SshCause.Closed, sshCauseAfterForceClose(Result.failure<Unit>(SftpFailure.SessionLost())))
        // A call already running can still end with the server's answer; it is thrown away too.
        assertEquals(SshCause.Closed, sshCauseAfterForceClose(Result.failure<Unit>(SftpFailure.PermissionDenied())))
        assertEquals(SshCause.Closed, sshCauseAfterForceClose(Result.failure<Unit>(SftpFailure.Ssh(authFailed))))
        assertThrows(IllegalStateException::class.java) {
            sshCauseAfterForceClose(Result.failure<Unit>(IllegalStateException("not SFTP")))
        }
        // Without a close by the app the same failures are not placed as closed.
        assertNull(sshCause(SftpFailure.SessionLost()))
        assertNull(sshCause(SftpFailure.AlreadyClosed()))
        assertTrue(sshCause(SftpFailure.Ssh(authFailed)) is SshCause.AuthFailed)
    }
}
