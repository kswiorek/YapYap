package org.yapyap.transport.network

import java.net.Inet6Address
import java.net.InetAddress

/**
 * The key of [address] on [interfaceName] in a [NetworkStateTracker] key set: `interface/address`, or null for a
 * loopback or link-local address (present without any real network). An IPv6 address is reduced to its /64 prefix:
 * privacy (temporary) addresses rotate the host part on their own schedule, which is not a network change.
 */
internal fun networkKey(interfaceName: String, address: InetAddress): String? {
    if (address.isLoopbackAddress || address.isLinkLocalAddress) return null
    val key = if (address is Inet6Address) {
        address.address.take(8).joinToString("") { "%02x".format(it) } + "::/64"
    } else {
        address.hostAddress
    }
    return "$interfaceName/$key"
}
