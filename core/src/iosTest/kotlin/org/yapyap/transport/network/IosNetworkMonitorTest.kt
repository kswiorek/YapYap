package org.yapyap.transport.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IosNetworkMonitorTest {
    private fun ipv6(vararg bytes: Int) = ByteArray(16) { (bytes.getOrNull(it) ?: 0).toByte() }

    @Test
    fun networkKey_ipv4_isInterfaceAndAddress() {
        assertEquals("en0/192.168.1.20", networkKey("en0", byteArrayOf(192.toByte(), 168.toByte(), 1, 20)))
    }

    @Test
    fun networkKey_ipv6_isInterfaceAndPrefix() {
        val address = ipv6(0x20, 0x01, 0x0d, 0xb8, 0, 1, 0, 2, 0xaa, 0xbb)

        assertEquals("pdp_ip0/20010db800010002::/64", networkKey("pdp_ip0", address))
    }

    @Test
    fun networkKey_loopbackAndLinkLocal_isNull() {
        assertNull(networkKey("lo0", byteArrayOf(127, 0, 0, 1)))
        assertNull(networkKey("en0", byteArrayOf(169.toByte(), 254.toByte(), 3, 4)))
        assertNull(networkKey("lo0", ipv6().also { it[15] = 1 }))
        assertNull(networkKey("en0", ipv6(0xfe, 0x80)))
    }
}
