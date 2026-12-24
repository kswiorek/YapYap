package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.WebRtc
import io.ktor.client.webrtc.WebRtcEngine
import io.ktor.client.webrtc.WebRtcPeerConnection
import org.yapyap.transport.webrtc.types.SenderEncoding

/** Mobile media is not built yet (docs/modules/av/design.md §13); the sender keeps libwebrtc's defaults. */
internal actual fun tuneSender(
    engine: WebRtcEngine,
    connection: WebRtcPeerConnection,
    sender: WebRtc.RtpSender,
    encoding: SenderEncoding,
    maxBitrateBps: Int,
    preferCodecs: Boolean,
) = Unit
