package org.yapyap.transport.webrtc.types

import org.yapyap.protocol.RemoteStreamId
import kotlin.time.Duration

/**
 * One statistics snapshot of a connection, read from the engine's untyped maps (docs/modules/webrtc-health.md §3).
 * Counters are cumulative since the stream started; rates come from comparing two snapshots.
 */
internal data class WebRtcConnectionStats(
    /** The candidate pair carrying the connection; null before ICE selects one. */
    val selectedPair: WebRtcCandidatePairStats?,
    val inbound: List<WebRtcInboundRtpStats>,
    val outbound: List<WebRtcOutboundRtpStats>,
    /** Local sources feeding our senders (the microphone's level is here). */
    val sources: List<WebRtcMediaSourceStats>,
)

/** The selected ICE candidate pair. */
internal data class WebRtcCandidatePairStats(
    val local: WebRtcCandidateType?,
    val remote: WebRtcCandidateType?,
    /** The latest STUN round trip on the pair. */
    val roundTrip: Duration?,
    /** The congestion controller's estimate of what we can send, bits per second. */
    val availableOutgoingBitrate: Long?,
)

/** How an ICE candidate was obtained (RFC 8445 §5.1.1). */
internal enum class WebRtcCandidateType { HOST, SERVER_REFLEXIVE, PEER_REFLEXIVE, RELAY }

/** A stream we receive. */
internal data class WebRtcInboundRtpStats(
    val kind: WebRtcMediaKind,
    /** The receiving track's id, as `trackEvents` reported it. */
    val trackId: String?,
    val mid: String?,
    val packetsReceived: Long,
    val packetsLost: Long,
    /** The received audio's level, 0.0 (silence) to 1.0 (full scale); null for video. */
    val audioLevel: Double?,
    /** The stream it is, as the media service named it on arrival; null when the track is not known (yet). */
    val stream: RemoteStreamId? = null,
)

/** A stream we send, with what the receiver reported back about it. */
internal data class WebRtcOutboundRtpStats(
    val kind: WebRtcMediaKind,
    val mid: String?,
    val packetsSent: Long,
    /** The receiver's latest report: the fraction of packets lost, 0.0 to 1.0. */
    val remoteFractionLost: Double?,
    /** The round trip measured from the receiver's reports. */
    val remoteRoundTrip: Duration?,
)

/** A local source attached to a sender. */
internal data class WebRtcMediaSourceStats(
    val kind: WebRtcMediaKind,
    /** The local track's id. */
    val trackId: String?,
    /** The captured audio's level, 0.0 to 1.0; null for video. */
    val audioLevel: Double?,
)
