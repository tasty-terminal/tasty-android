package dev.tasty.android.net.pairing

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.time.Instant
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

class ApprovalDenied : IOException()

/** The QR pins a fresh TLS certificate. The one-use ticket never goes to the rendezvous server. */
fun requestApproval(
    invite: PairingInvite,
    localId: String,
    socket: Socket,
) {
    require(localId.matches(Regex("[0-9a-f]{64}")) && localId != invite.host.deviceId)
    require(invite.validAt(Instant.now().epochSecond))
    val cert = CertificateFactory.getInstance("X.509").generateCertificate(invite.certificate.inputStream())
    val trust =
        KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("invitation", cert)
        }
    val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
    val tls = SSLContext.getInstance("TLS").apply { init(null, managers.trustManagers, null) }
    val address = invite.host.address
    socket.connect(InetSocketAddress(address, invite.port), 5000)
    (tls.socketFactory.createSocket(socket, address, invite.port, true) as SSLSocket).use { channel ->
        channel.soTimeout = 5000
        channel.sslParameters = channel.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        channel.startHandshake()
        check(
            channel.session.peerCertificates
                .first()
                .encoded
                .contentEquals(invite.certificate),
        )
        val remaining = invite.expires - Instant.now().epochSecond
        require(remaining in 1..600)
        channel.soTimeout = remaining.toInt() * 1000
        channel.outputStream.write("pair-v1 ${invite.ticket} $localId\n".toByteArray(Charsets.US_ASCII))
        when (channel.inputStream.read()) {
            'Y'.code -> require(invite.validAt(Instant.now().epochSecond))
            'N'.code -> throw ApprovalDenied()
            else -> throw IOException("Approval channel closed")
        }
    }
}
