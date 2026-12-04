package org.lanmesh.android

import org.junit.Assert.*
import org.junit.Test

class RelayAddressTest {
    @Test fun acceptsCopiedAddressesAndReportsInvalidPorts() {
        assertEquals(listOf("192.168.1.20:4321"), joinAddress("192.168.1.20:4321", "").addresses)
        assertEquals(listOf("[::1]:4321"), joinAddress("[::1]:4321", "").addresses)
        assertEquals(listOf("192.168.1.20:4321"), joinAddress("192.168.1.20", "4321").addresses)
        assertThrows(IllegalArgumentException::class.java) { joinAddress("192.168.1.20:70000", "") }
    }
    @Test fun numericAddresses() {
        assertEquals("192.168.1.20:4321", relayAddress(" 192.168.1.020 ", "4321"))
        assertEquals("[::1]:1", relayAddress("[::1]", "1"))
    }

    @Test fun rejectsInvalidEndpoints() {
        for ((host, port) in listOf("300.1.2.3" to "5", "localhost" to "9", "::1" to "65536",
            "1.2.3.4" to "0", "1.2.3.4" to "abc")) {
            assertThrows(IllegalArgumentException::class.java) { relayAddress(host, port) }
        }
    }
}
