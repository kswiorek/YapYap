package org.yapyap.routing.link

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.PeerId
import org.yapyap.routing.presence.PeerAvailabilityRegistry
import org.yapyap.routing.router.RoutingContext
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Tor remembers its lookup of an onion for minutes, also a miss, and also where the onion was before its device changed
 * network. When a dial fails that way although the peer is online, the lookup is stale and has to be dropped.
 *
 * A peer that just vanished counts as online for a while and its dials fail the same way, and dropping lookups costs the
 * connections to every other peer time. So each sign of life from a peer is good for one refresh.
 */
internal class StaleLookups(
    private val ctx: RoutingContext,
    private val availability: PeerAvailabilityRegistry,
) {
    private val lock = Mutex()

    /** When the peer had last been heard from as its lookup was refreshed; guarded by [lock]. */
    private val refreshedFor = mutableMapOf<PeerId, Instant>()

    /**
     * A dial to [peer] failed in a way a stale lookup explains. Returns how soon to try again if the lookups were
     * refreshed for it; null leaves the caller to its normal backoff.
     */
    suspend fun retryAfterFailedDial(peer: PeerId): Duration? = lock.withLock {
        if (!availability.isOnline(peer)) return null
        val lastSeen = availability.lastSeen(peer) ?: return null
        if (refreshedFor[peer] == lastSeen) return null
        // Throttled in the transport: then the next failure asks again.
        if (!ctx.torTransport.refreshOnionLookups()) return null
        refreshedFor[peer] = lastSeen
        AppLog.info(
            component = LogComponent.ROUTER,
            event = LogEvent.OUTBOX_ONLINE_DUE_SET,
            message = "Refreshed Tor lookups: dial to an online peer failed",
            fields = mapOf("peerId" to peer),
        )
        ctx.routerConfig.value.onionRefreshRetryDelay
    }
}
