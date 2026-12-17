package org.yapyap.routing.router

import org.yapyap.transport.webrtc.types.WebRtcReachability

/**
 * Whether this device can hold direct connections (WebRTC) on its current network, from a local
 * reachability check. Device-local, like [LocalTransportStatus]. Messages never depend on it (they
 * also travel through Tor and relays); large files do, since they only travel over direct connections.
 */
public enum class DirectLinkStatus {
    /** Not checked yet. */
    UNKNOWN,

    /** Direct connections are likely with anyone. */
    DIRECT,

    /**
     * Direct connections only with some peers: those on the same network, or peers that are
     * themselves reachable.
     */
    RESTRICTED,

    /** Direct connections can only go through a relay. */
    RELAYED_ONLY,

    /**
     * No direct connection can form on this network. Large files, which only travel over direct
     * connections, can't transfer until it changes.
     */
    UNAVAILABLE,
}

/**
 * Folds a probe into [DirectLinkStatus], the best kind of link it allows: a stable public mapping, then a
 * relay, then whatever partial direct reach is left. Host candidates alone are not [DirectLinkStatus.UNAVAILABLE]:
 * peers on the same network still connect.
 */
internal fun directLinkStatus(probe: WebRtcReachability?): DirectLinkStatus = when {
    probe == null -> DirectLinkStatus.UNKNOWN
    probe.reflexive && !probe.symmetricNat -> DirectLinkStatus.DIRECT
    probe.relay -> DirectLinkStatus.RELAYED_ONLY
    probe.reflexive || probe.host -> DirectLinkStatus.RESTRICTED
    else -> DirectLinkStatus.UNAVAILABLE
}
