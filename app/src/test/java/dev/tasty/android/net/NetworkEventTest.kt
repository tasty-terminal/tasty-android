package dev.tasty.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkEventTest {
    private val wifi = AppEvent.NetworkChanged(handle = 100, kind = NetworkKind.Wifi)
    private val cellular = AppEvent.NetworkChanged(handle = 200, kind = NetworkKind.Cellular)

    @Test
    fun theFirstNetworkIsAChange() {
        assertEquals(wifi, networkEvent(null, wifi))
    }

    @Test
    fun noNetworkAtTheStartSendsNothing() {
        assertNull(networkEvent(null, null))
    }

    @Test
    fun theSameNetworkSendsNothing() {
        assertNull(networkEvent(wifi, wifi))
        // New capabilities or link properties of the same network are not a change.
        assertNull(networkEvent(wifi, wifi.copy(kind = NetworkKind.Other)))
    }

    @Test
    fun anotherNetworkIsAChange() {
        assertEquals(cellular, networkEvent(wifi, cellular))
    }

    @Test
    fun losingTheNetworkIsALoss() {
        assertEquals(AppEvent.NetworkLost, networkEvent(wifi, null))
    }

    @Test
    fun aNetworkAfterALossIsAChange() {
        val lost = networkEvent(wifi, null)
        assertEquals(AppEvent.NetworkLost, lost)
        assertEquals(wifi, networkEvent(null, wifi))
        assertEquals(cellular, networkEvent(null, cellular))
    }
}
