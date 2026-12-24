package org.yapyap.transport.network

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import kotlin.time.Duration.Companion.milliseconds

/**
 * A [NetworkMonitor] that polls: every [NetworkMonitorConfig.pollInterval] it reads the usable interface/address keys
 * ([readKeys]; null when the platform could not tell) and feeds them to a [NetworkStateTracker] with the time since the previous poll
 * on [sleepClock], in milliseconds. The poll's own delay stops counting while the device sleeps and [sleepClock]
 * does not, so a long gap on it means the process did not run.
 *
 * Its poll loop runs for the life of the process, on daemon threads that never block exit: one per process.
 */
internal class PollingNetworkMonitor(
    private val readKeys: () -> Set<String>?,
    private val sleepClock: () -> Long,
    private val config: NetworkMonitorConfig = NetworkMonitorConfig(),
) : NetworkMonitor {
    private val tracker = NetworkStateTracker(settlePolls = config.settlePolls, wakeGap = config.wakeGap)

    private val _state = MutableStateFlow(checkNotNull(tracker.onPoll(readKeys() ?: emptySet(), null)))
    override val state: StateFlow<NetworkState> = _state.asStateFlow()

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("yapyap-network-monitor")).launch {
            var lastPollAt = sleepClock()
            while (true) {
                delay(config.pollInterval)
                val now = sleepClock()
                val sinceLastPoll = (now - lastPollAt).milliseconds
                lastPollAt = now
                // A failed read says nothing about the network: skip it rather than reporting "offline".
                val keys = readKeys() ?: continue
                val next = tracker.onPoll(keys, sinceLastPoll) ?: continue
                _state.value = next
                AppLog.info(
                    component = LogComponent.NETWORK,
                    event = LogEvent.NETWORK_CHANGED,
                    message = "Device network changed",
                    fields = mapOf(
                        "change" to next.change,
                        "online" to next.online,
                        "generation" to next.generation,
                        "interfaces" to keys.size,
                    ),
                )
            }
        }
    }
}
