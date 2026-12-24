package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.*

/** Media on iOS is not built yet (docs/modules/av/design.md §13.5); a track is added with `addTrack` there. */
internal actual fun addTrackOnOwnTransceiver(
    connection: WebRtcPeerConnection,
    track: WebRtcMedia.Track,
): WebRtc.RtpSender? = null
