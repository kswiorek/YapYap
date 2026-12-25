package org.yapyap.transport.tor.backend

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * After a network change was answered with one refresh: repeats [refresh] while [works] shows no sign that Tor
 * connects, up to [TorBackendConfig.networkRefreshRetries] times, each wait twice as long as the last.
 */
internal suspend fun refreshUntilWorking(
    works: Flow<Boolean>,
    config: TorBackendConfig,
    refresh: suspend () -> Unit,
) {
    var wait = config.networkRefreshRetryDelay
    repeat(config.networkRefreshRetries) {
        if (withTimeoutOrNull(wait) { works.first { it } } != null) return
        refresh()
        wait *= 2
    }
}
