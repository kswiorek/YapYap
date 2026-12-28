@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.IosRtpSender
import io.ktor.client.webrtc.WebRtc
import io.ktor.client.webrtc.WebRtcMedia
import io.ktor.client.webrtc.WebRtcPeerConnection
import io.ktor.client.webrtc.getNative
import io.ktor.client.webrtc.media.getNative
import kotlinx.cinterop.ExperimentalForeignApi

internal actual fun addTrackOnOwnTransceiver(
    connection: WebRtcPeerConnection,
    track: WebRtcMedia.Track,
): WebRtc.RtpSender? {
    val nativeTrack = when (track) {
        is WebRtcMedia.AudioTrack -> track.getNative()
        is WebRtcMedia.VideoTrack -> track.getNative()
        else -> error("Unsupported media track: $track")
    }
    val transceiver = checkNotNull(connection.getNative().addTransceiverWithTrack(nativeTrack)) {
        "The connection took no new track"
    }
    return IosRtpSender(transceiver.sender())
}
