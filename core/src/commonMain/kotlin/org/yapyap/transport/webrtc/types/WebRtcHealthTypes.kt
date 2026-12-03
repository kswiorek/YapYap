package org.yapyap.transport.webrtc.types

/**
 * What the local reachability probe found on this network: which kinds of ICE candidate a fresh connection
 * gathers. Facts only; what they mean for links is the router's call.
 */
internal data class WebRtcReachability(
    /** A local interface address: peers on the same network can connect. */
    val host: Boolean,
    /** A STUN server answered with our public mapping (server-reflexive): a direct link is likely. */
    val reflexive: Boolean,
    /**
     * Two STUN servers saw the same local socket at different public ports: a symmetric NAT, which defeats
     * hole punching unless the other side is open.
     */
    val symmetricNat: Boolean,
    /** A TURN server gave us a relay address: a link works through it whatever the NAT. */
    val relay: Boolean,
)
