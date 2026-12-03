package org.yapyap.routing.router

import org.yapyap.transport.webrtc.types.WebRtcReachability

/**
 * Whether this device can hold direct (WebRTC) links on its current network, in router vocabulary.
 * Device-local; the orchestrator lifts it to its public status. Tor links are [LocalLinkStatus]'s.
 */
internal enum class DirectReach {
    /** Not probed yet. */
    UNKNOWN,

    /** Our public mapping is stable: direct links are likely with any peer. */
    DIRECT,

    /**
     * Direct links work only in part: behind a symmetric NAT, or with no STUN answer at all (only peers on
     * the same network, or ones that are themselves open, connect).
     */
    DIRECT_RESTRICTED,

    /** No direct mapping, but a TURN relay answered: links go through it. */
    RELAYED_ONLY,

    /** No usable candidate at all (no network interface): no direct link can form. */
    UNAVAILABLE,
}

/**
 * Folds a probe into [DirectReach], the best kind of link it allows: a stable public mapping, then a
 * relay, then whatever partial direct reach is left. Host candidates alone are not [DirectReach.UNAVAILABLE]:
 * peers on the same network still connect.
 */
internal fun directReach(probe: WebRtcReachability?): DirectReach = when {
    probe == null -> DirectReach.UNKNOWN
    probe.reflexive && !probe.symmetricNat -> DirectReach.DIRECT
    probe.relay -> DirectReach.RELAYED_ONLY
    probe.reflexive || probe.host -> DirectReach.DIRECT_RESTRICTED
    else -> DirectReach.UNAVAILABLE
}
