package org.yapyap.transport.webrtc.types

import org.yapyap.protocol.PeerId

/** Raw payload received on a session's envelope data channel; [source] is the peer the channel belongs to. */
internal data class WebRtcEnvelopeFrame(
    val source: PeerId,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false
        other as WebRtcEnvelopeFrame
        if (source != other.source) return false
        if (!payload.contentEquals(other.payload)) return false
        return true
    }

    override fun hashCode(): Int {
        var result = source.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}
