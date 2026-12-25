package org.yapyap.routing.policy

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.PeerId
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RouterTransport

/**
 * Uses the most preferred open link (`RouterConfig.linkPreference`). Each retry takes the next one: a link can look open
 * after it died, and nothing confirmed what it was given last.
 */
internal class LinkPreferencePolicy(
    private val config: StateFlow<RouterConfig>,
) : OutboundPolicy {
    override fun resolve(
        target: PeerId,
        links: Set<RouterTransport>,
        retries: Long,
        forced: RouterTransport?
    ): ResolvedOutbound {
        val configSnapshot = config.value
        val open = configSnapshot.linkPreference.filter { it in links }
        val transport = forced ?: if (open.isEmpty()) null else open[(retries % open.size).toInt()]

        var retryDelay = configSnapshot.standbyRetryDelay

        if (retries <= configSnapshot.fastRetryBudget) {
            retryDelay = configSnapshot.getRetryDelay(transport ?: RouterTransport.TOR)
        }

        return ResolvedOutbound(transport, retryDelay)
    }
}
