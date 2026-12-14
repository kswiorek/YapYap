package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.WebRtcPeerConnection
import io.ktor.client.webrtc.getNative

internal actual fun receiverMid(connection: WebRtcPeerConnection, trackId: String): String? =
    withTransceivers(connection.getNative()) { transceivers ->
        transceivers.firstOrNull { it.receiver?.track()?.id() == trackId }?.mid
    }
