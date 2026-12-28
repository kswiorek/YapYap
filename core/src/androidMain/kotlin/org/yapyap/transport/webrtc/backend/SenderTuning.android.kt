package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.AndroidWebRtcEngine
import io.ktor.client.webrtc.WebRtc
import io.ktor.client.webrtc.WebRtcEngine
import io.ktor.client.webrtc.WebRtcPeerConnection
import io.ktor.client.webrtc.getNative
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpParameters
import org.webrtc.RtpSender
import org.yapyap.transport.webrtc.types.SenderDegradation
import org.yapyap.transport.webrtc.types.SenderEncoding

internal actual fun tuneSender(
    engine: WebRtcEngine,
    connection: WebRtcPeerConnection,
    sender: WebRtc.RtpSender,
    encoding: SenderEncoding,
    maxBitrateBps: Int,
    preferCodecs: Boolean,
) {
    val native = sender.getNative()
    val parameters = native.parameters
    parameters.degradationPreference = when (encoding.keep) {
        SenderDegradation.FRAME_RATE -> RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
        SenderDegradation.RESOLUTION -> RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
    }
    parameters.encodings.firstOrNull()?.let {
        it.maxBitrateBps = maxBitrateBps
        it.maxFramerate = encoding.maxFrameRate
        // [SenderEncoding.maxSize] is the source's here: a limited one shrinks its frames itself (AndroidVideo).
    }
    native.parameters = parameters
    if (preferCodecs) orderCodecs(engine, connection.getNative(), native, encoding.codecs)
}

/** Orders the codecs of the transceiver that sends through [sender] (docs/modules/av/design.md §9). */
private fun orderCodecs(engine: WebRtcEngine, connection: PeerConnection, sender: RtpSender, preferred: List<String>) {
    val factory = checkNotNull((engine as AndroidWebRtcEngine).config.rtcFactory) {
        "Codec preferences need the engine's PeerConnectionFactory"
    }
    val offered = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
    withTransceivers(connection) { transceivers ->
        transceivers.firstOrNull { it.sender.id() == sender.id() }?.setCodecPreferences(
            preferredCodecOrder(offered, preferred) { it.mimeType ?: "video/${it.name}" }
        )
    }
}
