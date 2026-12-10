package org.lanmesh.android

import org.junit.Assert.*
import org.junit.Test

class NetworkRouteTest {
    @Test fun onlyKnownWifiOrAnExplicitAttemptCanDial() {
        val office = NetworkRoute(1, "Wi-Fi", "wifi:公司")
        val mobile = NetworkRoute(2, "移动网络", null)
        val home = NetworkRoute(3, "Wi-Fi", "wifi:家庭")
        val routes = listOf(office, mobile, home, office.copy(handle = 4))
        fun automatic(keys: Set<String>) = routes.map { it.allows(keys, false) }
        assertEquals(listOf(true, false, false, true), automatic(setOf("wifi:公司")))
        assertEquals(listOf(false, false, true, false), automatic(setOf("wifi:家庭")))
        assertEquals(listOf(true, false, true, true), automatic(setOf("wifi:公司", "wifi:家庭")))
        assertFalse(office.allows(emptySet(), false))
        assertTrue(mobile.allows(emptySet(), true))
        assertFalse(NetworkRoute(null, "网络已断开", null).allows(emptySet(), true))
    }
}
