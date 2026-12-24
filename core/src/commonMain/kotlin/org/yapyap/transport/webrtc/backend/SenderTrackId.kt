package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.WebRtcMedia
import io.ktor.client.webrtc.WebRtcPeerConnection

/**
 * The sender's own id for [track], which [connection] receives (docs/modules/av/design.md §13.1): the track's transceiver
 * mid, looked up in [remoteSdp]'s `a=msid`, the remote description as text (never the connection's own, which is
 * unsafe to read off its signalling lock). The received track's own id is not it when this side's transceiver
 * took the remote m-line. Null where the platform cannot see transceivers, or the description names no track for
 * that mid.
 */
internal fun senderTrackId(remoteSdp: String?, connection: WebRtcPeerConnection, track: WebRtcMedia.Track): String? {
    val sdp = remoteSdp ?: return null
    val mid = receiverMid(connection, track.id) ?: return null
    return msidTrackId(sdp, mid)
}

/** The mid of [connection]'s transceiver whose receiver holds the track [trackId]; null when none does or unknown. */
internal expect fun receiverMid(connection: WebRtcPeerConnection, trackId: String): String?

/** The track id in the `a=msid:<stream> <track>` line of [sdp]'s media section [mid]; null without one. */
internal fun msidTrackId(sdp: String, mid: String): String? {
    var sectionMid: String? = null
    var sectionTrack: String? = null
    for (line in sdp.lineSequence().map { it.trimEnd('\r') }) {
        when {
            line.startsWith("m=") -> {
                if (sectionMid == mid && sectionTrack != null) return sectionTrack
                sectionMid = null
                sectionTrack = null
            }

            line.startsWith("a=mid:") -> sectionMid = line.removePrefix("a=mid:").trim()
            line.startsWith("a=msid:") ->
                sectionTrack = line.removePrefix("a=msid:").trim().split(' ').getOrNull(1)?.takeIf { it.isNotEmpty() }
        }
    }
    return sectionTrack.takeIf { sectionMid == mid }
}
