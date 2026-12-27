package dev.tasty.android.net.pairing

import java.net.InetAddress
import java.util.Base64

private val deviceKey = Regex("[0-9a-f]{64}")

// The demo listens on one LAN address for both TLS approval and UDP rendezvous.
class PairedHost private constructor(
    val address: String,
    val port: Int,
    val serverKey: String,
    val deviceId: String,
) {
    fun encode(): String = "$address|$port|$serverKey|$deviceId"

    companion object {
        fun parse(value: String): PairedHost {
            val parts = value.split('|')
            require(parts.size == 4)
            val (address, udp, server, peer) = parts
            val octets = address.split('.')
            require(octets.size == 4 && octets.all { it.toIntOrNull() in 0..255 && it.toInt().toString() == it })
            val ip = InetAddress.getByAddress(octets.map { it.toInt().toByte() }.toByteArray())
            require(ip.isSiteLocalAddress && octets.last() !in setOf("0", "255"))
            require(server.matches(deviceKey) && peer.matches(deviceKey) && server != peer)
            return PairedHost(address, udp.toInt().also { require(it in 1024..65535) }, server, peer)
        }
    }
}

/** One-use QR contents. Never serialize or log the invitation after scanning. */
class PairingInvite private constructor(
    val host: PairedHost,
    val port: Int,
    val expires: Long,
    internal val ticket: String,
    internal val certificate: ByteArray,
) {
    fun validAt(now: Long): Boolean = expires > now && expires <= now + 600

    companion object {
        fun parse(
            value: String,
            now: Long,
        ): PairingInvite {
            require(value.length in 1..2048)
            val parts = value.split('|')
            require(parts.size == 9 && parts[0] == "tasty-pair-v1")
            val host = PairedHost.parse(parts.subList(1, 5).joinToString("|"))
            val port = parts[5].toInt()
            require(port in 1024..65535 && parts[7].matches(deviceKey))
            val cert = Base64.getUrlDecoder().decode(parts[8])
            require(cert.size in 128..1024)
            return PairingInvite(host, port, parts[6].toLong(), parts[7], cert).also {
                require(it.validAt(now))
            }
        }
    }
}
