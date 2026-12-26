@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.transport.network

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import org.yapyap.transport.ipAddress
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs
import platform.posix.CLOCK_MONOTONIC_RAW
import platform.posix.clock_gettime_nsec_np

/**
 * iOS [NetworkMonitor]: the addresses of the interfaces that are up, polled into a [NetworkStateTracker]. The clock
 * goes on while the phone sleeps or the app is suspended and the poll does not, so coming back shows as a gap.
 * Process-wide singleton, started on first use.
 */
internal object IosNetworkMonitor : NetworkMonitor by PollingNetworkMonitor(
    readKeys = ::interfaceKeys,
    sleepClock = ::monotonicMillis,
)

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
            ipAddress(address.pointed)?.let { networkKey(name, it) }
        }.toSet()
    } finally {
        freeifaddrs(first.value)
    }
}
