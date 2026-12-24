package org.yapyap.transport.webrtc.types

import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RemoteStreamId

internal enum class WebRtcMediaKind { AUDIO, VIDEO }

/**
 * How a local video track is sent (docs/modules/av/design.md §9), set by the media service per source and applied by the
 * backend to every sender of it.
 */
internal data class SenderEncoding(
    /** Codec mime types (`video/H264`) to prefer, in order; the rest the engine offers follow them. */
    val codecs: List<String>,
    val maxBitrateBps: Int,
    val maxFrameRate: Int,
    /** What the encoder keeps when the network or the CPU cannot hold both. */
    val keep: SenderDegradation,
    /** The most the source sends in total over every connection, split evenly between them; null: no cap. */
    val budgetBps: Int?,
) {
    init {
        require(maxBitrateBps > 0 && maxFrameRate > 0) { "Bitrate and frame rate are positive" }
        require(budgetBps == null || budgetBps > 0) { "A budget is positive" }
    }
}

internal enum class SenderDegradation { FRAME_RATE, RESOLUTION }

/** A stream a peer device sends us, started or ended (docs/modules/av/design.md §8.6). */
internal sealed interface WebRtcRemoteStreamEvent {
    val peer: PeerId
    val stream: RemoteStreamId

    /**
     * [peer] started sending a stream, now registered with the media service as [stream]. [trackId] is the
     * sender's own id for the track (its source's role), read from the remote description (docs/modules/av/design.md
     * §13.1); the received track's own id where the platform cannot tell.
     */
    data class Added(
        override val peer: PeerId,
        override val stream: RemoteStreamId,
        val kind: WebRtcMediaKind,
        val trackId: String,
    ) : WebRtcRemoteStreamEvent

    /** The stream ended: [peer] removed it, or the connection closed. */
    data class Ended(override val peer: PeerId, override val stream: RemoteStreamId) : WebRtcRemoteStreamEvent
}
