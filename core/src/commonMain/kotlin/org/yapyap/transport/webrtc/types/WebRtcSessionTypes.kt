package org.yapyap.transport.webrtc.types

import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.transport.session.SessionPhase
import org.yapyap.transport.session.SessionStatus

/** WebRTC sessions use the transport-agnostic lifecycle (see [SessionPhase]). */
internal typealias WebRtcSessionPhase = SessionPhase

/**
 * Last-known session lifecycle state for one remote peer.
 *
 * Contract: [phase] is `CONNECTED` if and only if the envelope data channel to [peerId] is
 * open and can carry data immediately — the same predicate as
 * [hasSession][org.yapyap.transport.webrtc.transport.WebRtcTransport.hasSession]. In
 * particular `CONNECTED` is emitted on envelope-channel OPEN, never on peer-connection
 * CONNECTED (the channel opens strictly after the connection), and every channel close —
 * orderly or abrupt — lands here as `CLOSED`/`FAILED`, so a stored state can
 * never go stale relative to the channel. Subscribers may treat a replayed `CONNECTED`
 * as ground truth, not as a hint.
 */
internal data class WebRtcSessionState(
    val peerId: PeerId,
    override val phase: WebRtcSessionPhase,
    override val reason: String? = null,
    /**
     * Which connection this is: a number new with every `CONNECTED`, kept by the phases after it. A session
     * replaced between two reads (closed and reopened) shows as a new number even where the phase looks the same.
     */
    val connection: Long = 0,
) : SessionStatus

internal sealed interface WebRtcSessionEvent {
    val peer: PeerId

    data class Connecting(override val peer: PeerId) : WebRtcSessionEvent

    /**
     * The envelope data channel to [peer] reached OPEN. Never emitted for peer-connection
     * CONNECTED alone — see the [WebRtcSessionState] contract.
     */
    data class Connected(override val peer: PeerId) : WebRtcSessionEvent
    data class Closed(override val peer: PeerId) : WebRtcSessionEvent
    data class Failed(override val peer: PeerId, val reason: String) : WebRtcSessionEvent
}

/**
 * A signal on its way to the peer. [overSession] says the session it belongs to can carry it on its own
 * envelope channel (open, connected, no ICE restart in flight); otherwise it goes over Tor (design §7.3).
 */
internal data class OutgoingWebRtcSignal(
    val signal: WebRtcSignal,
    val overSession: Boolean,
)
