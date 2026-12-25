@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.transport.network

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.flow.StateFlow
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.CLOCK_MONOTONIC_RAW
import platform.posix.clock_gettime_nsec_np
import platform.posix.sockaddr_in
import platform.posix.sockaddr_in6

/**
 * iOS [NetworkMonitor]: the addresses of the interfaces that are up, polled into a [NetworkStateTracker]. The clock
 * goes on while the phone sleeps or the app is suspended and the poll does not, so coming back shows as a gap.
 * One per process ([shared]).
 */
internal class IosNetworkMonitor private constructor() : NetworkMonitor {
    override val state: StateFlow<NetworkState> =
        PollingNetworkMonitor(readKeys = ::interfaceKeys, sleepClock = ::monotonicMillis).state

    companion object {
        val shared: IosNetworkMonitor by lazy { IosNetworkMonitor() }
    }
}

private fun monotonicMillis(): Long =
    (clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW.convert()) / 1_000_000uL).toLong()

/** The `interface/address` keys of the usable addresses, or null when they cannot be read. */
internal fun interfaceKeys(): Set<String>? = memScoped {
    val first = allocPointerTo<ifaddrs>()
    if (getifaddrs(first.ptr) != 0) return null
    try {
        generateSequence(first.value) { it.pointed.ifa_next }.mapNotNull { entry ->
            val name = entry.pointed.ifa_name?.reinterpret<ByteVar>()?.toKString() ?: return@mapNotNull null
            val address = entry.pointed.ifa_addr ?: return@mapNotNull null
            val bytes = when (address.pointed.sa_family.toInt()) {
                AF_INET -> address.reinterpret<sockaddr_in>().pointed.sin_addr.ptr.reinterpret<UByteVar>()
                    .let { raw -> ByteArray(4) { raw[it].toByte() } }

                AF_INET6 -> address.reinterpret<sockaddr_in6>().pointed.sin6_addr.ptr.reinterpret<UByteVar>()
                    .let { raw -> ByteArray(16) { raw[it].toByte() } }

                else -> return@mapNotNull null
            }
            networkKey(name, bytes)
        }.toSet()
    } finally {
        freeifaddrs(first.value)
    }
}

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
