package org.yapyap.transport.network

/**
 * The key of [address] (4 or 16 bytes) on [interfaceName] in a [NetworkStateTracker] key set, or null for a loopback
 * or link-local address (present without any real network). An IPv6 address is reduced to its /64 prefix: privacy
 * addresses rotate the host part on their own schedule, which is not a network change.
 */
internal fun networkKey(interfaceName: String, address: ByteArray): String? {
    val first = address[0].toInt() and 0xff
    val second = address[1].toInt() and 0xff
    if (address.size == 4) {
        if (first == 127 || (first == 169 && second == 254)) return null
        return "$interfaceName/${address.joinToString(".") { (it.toInt() and 0xff).toString() }}"
    }
    val loopback = address.last() == 1.toByte() && address.dropLast(1).all { it == 0.toByte() }
    if (loopback || (first == 0xfe && (second and 0xc0) == 0x80)) return null
    return "$interfaceName/${address.copyOf(8).toHexString()}::/64"
}
