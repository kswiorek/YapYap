package org.yapyap.transport.webrtc.backend

import dev.onvoid.webrtc.RTCDegradationPreference
import dev.onvoid.webrtc.RTCResolutionRestriction
import dev.onvoid.webrtc.RTCRtpSender
import dev.onvoid.webrtc.media.MediaType
import io.ktor.client.webrtc.JvmWebRtcEngine
import io.ktor.client.webrtc.WebRtc
import io.ktor.client.webrtc.WebRtcEngine
import io.ktor.client.webrtc.WebRtcPeerConnection
import io.ktor.client.webrtc.getNative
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
        SenderDegradation.FRAME_RATE -> RTCDegradationPreference.MAINTAIN_FRAMERATE
        SenderDegradation.RESOLUTION -> RTCDegradationPreference.MAINTAIN_RESOLUTION
    }
    parameters.encodings.firstOrNull()?.let {
        it.maxBitrate = maxBitrateBps
        it.maxFramerate = encoding.maxFrameRate.toDouble()
        it.scaleResolutionDownTo = encoding.maxSize?.let { size -> RTCResolutionRestriction(size.width, size.height) }
    }
    native.parameters = parameters
    if (preferCodecs) orderCodecs(engine, connection, native, encoding.codecs)
}

/** Orders the codecs of the transceiver that sends through [sender] (docs/modules/av/design.md §9). */
private fun orderCodecs(engine: WebRtcEngine, connection: WebRtcPeerConnection, sender: RTCRtpSender, preferred: List<String>) {
    val factory = checkNotNull((engine as JvmWebRtcEngine).config.rtcFactory) {
        "Codec preferences need the engine's PeerConnectionFactory"
    }
    val transceiver = connection.getNative().transceivers.firstOrNull { it.sender.id == sender.id } ?: return
    val offered = factory.getRtpSenderCapabilities(MediaType.VIDEO).codecs
    transceiver.codecPreferences = preferredCodecOrder(offered, preferred) { it.mimeType }
}
