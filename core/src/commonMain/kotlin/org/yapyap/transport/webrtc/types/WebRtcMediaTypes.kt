package org.yapyap.transport.webrtc.types

import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RemoteStreamId

internal enum class WebRtcMediaKind { AUDIO, VIDEO }

/** A stream a peer device sends us, started or ended (docs/av/design.md §8.6). */
internal sealed interface WebRtcRemoteStreamEvent {
    val peer: PeerId
    val stream: RemoteStreamId

    /**
     * [peer] started sending a stream, now registered with the media service as [stream]. [trackId] is the
     * sender's own id for the track (its source's role), read from the remote description (docs/av/design.md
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
