package dev.tasty.android.net

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.DiscoveryFailureKind
import uniffi.tasty_net.EffectiveTargetRecord
import uniffi.tasty_net.HandshakeFailure
import uniffi.tasty_net.HostKeyReasonKind
import uniffi.tasty_net.Rejection
import uniffi.tasty_net.SshFailure
import uniffi.tasty_net.TunnelFailure

/**
 * The library's retry answer for the failures of an SSH open, which the screens offer as they
 * are ([SshCause] carries none). It calls the library, so it runs on a device.
 */
@RunWith(AndroidJUnit4::class)
class SshRetryTest {
    private val authFailed = SshFailure.AuthFailed("me", "box", listOf("publickey"), emptyList())

    private fun target(host: String) = EffectiveTargetRecord(host, 22u, "me", "")

    @Test
    fun theRetryAnswerOfEachSshOpenFailure() {
        val cases =
            listOf(
                "Rejected(Busy)" to HandshakeFailure.Rejected(Rejection.Busy, "busy", null) to true,
                "Protocol" to HandshakeFailure.Protocol("bad frame") to false,
                "TimedOut" to HandshakeFailure.TimedOut() to true,
                "Cancelled" to HandshakeFailure.Cancelled() to false,
                "Discovery(ssh)" to
                    HandshakeFailure.Discovery(DiscoveryFailureKind.SSH_CONNECTION_FAILED, null, authFailed) to true,
                "Discovery(PortParseFailed)" to
                    HandshakeFailure.Discovery(DiscoveryFailureKind.PORT_PARSE_FAILED, 0, null) to true,
                "Tunnel(Ssh)" to HandshakeFailure.Tunnel(TunnelFailure.Ssh(authFailed)) to true,
                "Tunnel(LocalPort)" to HandshakeFailure.Tunnel(TunnelFailure.LocalPort("in use")) to true,
                "RemoteListenerAbsent" to HandshakeFailure.RemoteListenerAbsent(7000u) to true,
                "Ssh(NotFound)" to HandshakeFailure.Ssh(SshFailure.NotFound(listOf("config"))) to true,
                "Ssh(AuthFailed)" to HandshakeFailure.Ssh(authFailed) to false,
                "Ssh(HostKey)" to
                    HandshakeFailure.Ssh(SshFailure.HostKey("box", "ssh-ed25519", HostKeyReasonKind.Unknown)) to false,
                "Ssh(UserRequired)" to HandshakeFailure.Ssh(SshFailure.UserRequired("box")) to false,
                // Administratively prohibited (1) and unknown channel type (3) do not change.
                "ChannelOpenRefused(1)" to HandshakeFailure.ChannelOpenRefused(1u) to false,
                "ChannelOpenRefused(2)" to HandshakeFailure.ChannelOpenRefused(2u) to true,
                "ChannelOpenRefused(3)" to HandshakeFailure.ChannelOpenRefused(3u) to false,
                "ChannelOpenRefused(4)" to HandshakeFailure.ChannelOpenRefused(4u) to true,
                "TargetMismatch" to HandshakeFailure.TargetMismatch(target("a"), target("b")) to false,
                "UnknownSshTarget" to HandshakeFailure.UnknownSshTarget("box") to false,
                "NoPortDiscovery" to HandshakeFailure.NoPortDiscovery("box") to false,
                "NoSshSetup" to HandshakeFailure.NoSshSetup() to false,
                "Other" to HandshakeFailure.Other("other") to false,
            )
        val wrong = cases.filter { (named, expected) -> named.second.isRetryable() != expected }.map { it.first.first }
        assertEquals(emptyList<String>(), wrong)
        assertEquals(22, cases.size)
    }
}
