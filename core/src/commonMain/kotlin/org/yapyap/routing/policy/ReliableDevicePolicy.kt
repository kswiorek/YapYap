package org.yapyap.routing.policy

import org.yapyap.protocol.PeerId
import org.yapyap.routing.presence.PeerAvailabilityRegistry
import org.yapyap.routing.router.RoutingContext

/**
 * Asks devices with an open link only, as [DefaultSyncPeerPolicy] does, the most reliable first
 * ([PeerAvailabilityRegistry.reliabilityScore]). Devices whose earlier attempt went unanswered come last, and before
 * them those [doubted] names. This device needs no link, and goes before the others when it is a candidate.
 */
internal class ReliableDevicePolicy(
    private val ctx: RoutingContext,
    private val availability: PeerAvailabilityRegistry,
    private val doubted: () -> Set<PeerId>,
) : SyncPeerPolicy {

    override fun pickNextDevice(
        candidates: List<PeerId>,
        declined: Set<PeerId>,
        unanswered: Set<PeerId>,
    ): PeerId? {
        val doubted = doubted()
        val unmeasured = ctx.routerConfig.value.initialReliability
        return candidates
            .filter { it !in declined && (it == ctx.localDeviceId || ctx.peerLinks.linksOf(it).isNotEmpty()) }
            .minWithOrNull(
                compareBy(
                    { it in unanswered },
                    { it != ctx.localDeviceId },
                    { it in doubted },
                    { -(availability.reliabilityScore(it) ?: unmeasured) },
                ),
            )
    }
}
