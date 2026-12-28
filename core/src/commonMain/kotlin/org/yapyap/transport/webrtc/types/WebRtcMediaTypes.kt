package org.yapyap.transport.webrtc.types

import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RemoteStreamId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal enum class WebRtcMediaKind { AUDIO, VIDEO }

/** A frame size in pixels, given lying down; it bounds a frame standing up just the same. */
internal data class FrameSize(val width: Int, val height: Int) {
    init {
        require(width > 0 && height > 0) { "A frame size is positive: ${width}x$height" }
    }
}

/**
 * How a local video track is sent (docs/modules/av/design.md §9), set by the media service per source and applied by the
 * backend to every sender of it.
 */
internal data class SenderEncoding(
    /** Codec mime types (`video/H264`) to prefer, in order; the rest the engine offers follow them. */
    val codecs: List<String>,
    val maxBitrateBps: Int,
    val maxFrameRate: Int,
    /** The largest frames to send; null: as the source has them. */
    val maxSize: FrameSize?,
    /** What the encoder keeps when the network or the CPU cannot hold both. */
    val keep: SenderDegradation,
    /** The most all video is sent in together, split evenly between every video each connection is sent; null: no cap. */
    val budgetBps: Int?,
) {
    init {
        require(maxBitrateBps > 0 && maxFrameRate > 0) { "Bitrate and frame rate are positive" }
        require(budgetBps == null || budgetBps > 0) { "A budget is positive" }
    }
}

internal enum class SenderDegradation { FRAME_RATE, RESOLUTION }

/**
 * The most a microphone is sent in, by this device and to it (docs/modules/av/design.md §9): Opus at [maxBitrateBps], in
 * packets of [packet] each. Longer packets save as much as a lower bitrate, as each carries its headers.
 */
internal data class VoiceLimit(val maxBitrateBps: Int, val packet: Duration) {
    init {
        require(maxBitrateBps in OPUS_BITRATES) { "Opus takes $OPUS_BITRATES bit/s: $maxBitrateBps" }
        require(packet in OPUS_PACKETS) { "Opus takes packets of $OPUS_PACKETS: $packet" }
    }

    companion object {
        /** What Opus takes (RFC 7587). */
        val OPUS_BITRATES: IntRange = 6_000..510_000
        private val OPUS_PACKETS = 10.milliseconds..120.milliseconds
    }
}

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
