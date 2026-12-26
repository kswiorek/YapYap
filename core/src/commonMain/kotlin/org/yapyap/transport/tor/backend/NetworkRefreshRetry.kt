package org.yapyap.transport.tor.backend

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * After a network change was answered with one refresh: repeats [refresh] while [works] shows no sign that Tor
 * connects, up to [TorBackendConfig.networkRefreshRetries] times. The waits stay the same, since the network can start
 * to carry traffic right after any of them.
 */
internal suspend fun refreshUntilWorking(
    works: Flow<Boolean>,
    config: TorBackendConfig,
    refresh: suspend () -> Unit,
) {
    repeat(config.networkRefreshRetries) {
        if (withTimeoutOrNull(config.networkRefreshRetryDelay) { works.first { it } } != null) return
        refresh()
    }
}
