package org.yapyap.transport.webrtc.backend

import dev.onvoid.webrtc.RTCRtpTransceiverInit
import io.ktor.client.webrtc.*
import io.ktor.client.webrtc.media.*

internal actual fun addTrackOnOwnTransceiver(
    connection: WebRtcPeerConnection,
    track: WebRtcMedia.Track,
): WebRtc.RtpSender? {
    val nativeTrack = when (track) {
        is WebRtcMedia.AudioTrack -> track.getNative()
        is WebRtcMedia.VideoTrack -> track.getNative()
        else -> error("Unsupported media track: $track")
    }
    val transceiver = connection.getNative().addTransceiver(nativeTrack, RTCRtpTransceiverInit())
    return JvmRtpSender(transceiver.sender)
}
