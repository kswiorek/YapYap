package org.yapyap.transport.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.SystemClock
import kotlinx.coroutines.flow.StateFlow

/**
 * Android [NetworkMonitor]: the addresses of the app's default network, as ConnectivityManager's callback reports
 * them, polled into a [NetworkStateTracker]. Sleep shows as a gap in elapsed realtime, which counts deep sleep (Doze)
 * while the poll's delay does not. Process-wide: one per process ([of]).
 */
internal class AndroidNetworkMonitor private constructor(connectivity: ConnectivityManager) : NetworkMonitor {
    // The callback's thread writes these, the poll reads [keys].
    private var defaultNetwork: Network? = connectivity.activeNetwork

    @Volatile
    private var keys: Set<String> = defaultNetwork?.let(connectivity::getLinkProperties)?.let(::keysOf).orEmpty()

    private val polling = PollingNetworkMonitor(readKeys = { keys }, sleepClock = SystemClock::elapsedRealtime)
    override val state: StateFlow<NetworkState> = polling.state

    init {
        // A new default network reports its addresses right after it becomes available; one that is lost without a
        // replacement leaves none.
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                defaultNetwork = network
                keys = keysOf(linkProperties)
            }

            override fun onLost(network: Network) {
                if (network != defaultNetwork) return
                defaultNetwork = null
                keys = emptySet()
            }
        })
    }

    private fun keysOf(linkProperties: LinkProperties): Set<String> =
        linkProperties.linkAddresses.mapNotNull { networkKey(linkProperties.interfaceName.orEmpty(), it.address.address) }
            .toSet()

    companion object {
        @Volatile
        private var instance: AndroidNetworkMonitor? = null

        fun of(context: Context): AndroidNetworkMonitor =
            instance ?: synchronized(this) {
                instance ?: AndroidNetworkMonitor(context.getSystemService(ConnectivityManager::class.java))
                    .also { instance = it }
            }
    }
}
