package dev.tasty.android.net

import dev.tasty.android.net.pairing.PairedHost
import dev.tasty.android.net.pairing.PairingInvite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

class PairingInviteTest {
    private val host = "192.168.1.5|3478|${"a".repeat(64)}|${"b".repeat(64)}"
    private val secret = "e".repeat(64)
    private val certificate = Base64.getUrlEncoder().encodeToString(ByteArray(256))
    private val qr = "tasty-pair-v1|$host|4096|1100|$secret|$certificate"

    @Test
    fun onlyThePublicRouteSurvives() {
        val invite = PairingInvite.parse(qr, 1000)
        assertEquals(host, PairedHost.parse(invite.host.encode()).encode())
        assertFalse(invite.toString().contains(secret))
        assertFalse(invite.validAt(1100))
    }

    @Test
    fun refusesStaleOrUnboundedTickets() {
        for (now in listOf(1100L, 1200L, 499L)) {
            assertThrows(IllegalArgumentException::class.java) { PairingInvite.parse(qr, now) }
        }
    }

    @Test
    fun refusesAmbiguousAddressesAndMalformedInvites() {
        val badHosts = listOf("localhost", "127.0.0.1", "8.8.8.8", "10.1.0.256", "10.0.0.02", "192.168.1.255")
        val badInvites =
            badHosts.map { qr.replace("192.168.1.5", it) } +
                listOf(
                    qr.replace("3478", "0"),
                    qr.replace("4096", "65536"),
                    qr.replace("pair-v1", "pair-v2"),
                    qr.replace(secret, "x"),
                    qr.replace("b".repeat(64), "a".repeat(64)),
                    "$qr|extra",
                    qr.take(90),
                    qr.repeat(10),
                )
        for (bad in badInvites) {
            assertThrows(IllegalArgumentException::class.java) { PairingInvite.parse(bad, 1000) }
        }
    }
}
