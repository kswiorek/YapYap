package org.yapyap.transport.push

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PublicAddressTest {

    private fun v4(address: String) = address.split('.').map { it.toInt().toByte() }.toByteArray()

    /** An IPv6 address from its eight groups. */
    private fun v6(vararg groups: Int) = groups.flatMap { listOf((it shr 8).toByte(), it.toByte()) }.toByteArray()

    @Test
    fun isPublicAddress_internetHosts_areTrue() {
        for (address in listOf("1.1.1.1", "8.8.8.8", "100.63.255.255", "172.15.0.1", "172.32.0.1", "192.167.1.1", "223.255.255.255")) {
            assertTrue(isPublicAddress(v4(address)), address)
        }
        assertTrue(isPublicAddress(v6(0x2606, 0x4700, 0x4700, 0, 0, 0, 0, 0x1111)))
        assertTrue(isPublicAddress(v6(0x2a00, 0x1450, 0, 0, 0, 0, 0, 1)))
    }

    @Test
    fun isPublicAddress_specialIpv4Blocks_areFalse() {
        for (address in listOf(
            "0.0.0.0", "10.1.2.3", "100.64.0.1", "127.0.0.1", "127.255.255.254", "169.254.169.254", "172.16.0.1",
            "172.31.255.255", "192.0.0.1", "192.0.2.1", "192.168.1.1", "198.18.0.1", "198.19.255.255", "198.51.100.1",
            "203.0.113.1", "224.0.0.1", "240.0.0.1", "255.255.255.255",
        )) {
            assertFalse(isPublicAddress(v4(address)), address)
        }
    }

    @Test
    fun isPublicAddress_specialIpv6Blocks_areFalse() {
        assertFalse(isPublicAddress(v6(0, 0, 0, 0, 0, 0, 0, 0)), "unspecified")
        assertFalse(isPublicAddress(v6(0, 0, 0, 0, 0, 0, 0, 1)), "loopback")
        assertFalse(isPublicAddress(v6(0xfe80, 0, 0, 0, 0, 0, 0, 1)), "link-local")
        assertFalse(isPublicAddress(v6(0xfd12, 0x3456, 0, 0, 0, 0, 0, 1)), "unique local")
        assertFalse(isPublicAddress(v6(0xff02, 0, 0, 0, 0, 0, 0, 1)), "multicast")
        assertFalse(isPublicAddress(v6(0x2001, 0xdb8, 0, 0, 0, 0, 0, 1)), "documentation")
        assertFalse(isPublicAddress(v6(0x2001, 0, 0, 0, 0, 0, 0, 1)), "Teredo")
    }

    @Test
    fun isPublicAddress_ipv6WrappingIpv4_isJudgedByTheIpv4() {
        val mappedLoopback = v6(0, 0, 0, 0, 0, 0xffff, 0x7f00, 1)
        val mappedPublic = v6(0, 0, 0, 0, 0, 0xffff, 0x0808, 0x0808)
        val nat64Private = v6(0x64, 0xff9b, 0, 0, 0, 0, 0x0a00, 1)
        val sixToFourPrivate = v6(0x2002, 0xc0a8, 0x0101, 0, 0, 0, 0, 1)

        assertFalse(isPublicAddress(mappedLoopback))
        assertTrue(isPublicAddress(mappedPublic))
        assertFalse(isPublicAddress(nat64Private))
        assertFalse(isPublicAddress(sixToFourPrivate))
    }

    @Test
    fun isPublicAddress_notAnAddress_isFalse() {
        assertFalse(isPublicAddress(ByteArray(5)))
    }
}
