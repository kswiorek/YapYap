package org.yapyap.transport.network

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How a [PollingNetworkMonitor] polls. Fixed for the process, which has one monitor for every node it runs. */
internal data class NetworkMonitorConfig(
    /** How often the interfaces and addresses are read. */
    val pollInterval: Duration = 2.seconds,
    /** Consecutive polls that must agree on a new set of addresses before the network counts as changed. */
    val settlePolls: Int = 2,
    /** Time between two polls that means the process did not run (sleep): only a suspended one misses that many. */
    val wakeGap: Duration = 30.seconds,
) {
    init {
        require(pollInterval > Duration.ZERO) { "pollInterval must be > 0" }
        require(settlePolls > 0) { "settlePolls must be > 0" }
        // Otherwise every ordinary poll would look like a wake from sleep.
        require(wakeGap > pollInterval) { "wakeGap must exceed pollInterval" }
    }
}
