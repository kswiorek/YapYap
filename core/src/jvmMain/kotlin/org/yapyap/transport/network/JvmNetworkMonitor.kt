package org.yapyap.transport.network

import java.net.NetworkInterface

/**
 * Desktop [NetworkMonitor]: polls the OS interface list (the JDK has no
 * connectivity callback) and detects sleep from wall-clock gaps between polls.
 * Process-wide singleton, started on first use.
 */
internal object JvmNetworkMonitor : NetworkMonitor by PollingNetworkMonitor(
    readKeys = ::usableInterfaceKeys,
    sleepClock = System::currentTimeMillis,
)

/** One key per usable address of every interface that is up ([networkKey]); null when the OS refused to enumerate. */
private fun usableInterfaceKeys(): Set<String>? = runCatching {
    NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { nif -> nif.inetAddresses.toList().mapNotNull { networkKey(nif.name, it.address) } }
        .toSet()
}.getOrNull()
