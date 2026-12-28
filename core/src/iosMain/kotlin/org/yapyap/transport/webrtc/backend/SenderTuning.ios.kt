@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.transport.webrtc.backend

import WebRTC.RTCDegradationPreference
import WebRTC.RTCPeerConnection
import WebRTC.RTCRtpCodecCapability
import WebRTC.RTCRtpEncodingParameters
import WebRTC.RTCRtpSender
import WebRTC.RTCRtpTransceiver
import WebRTCBridge.yapVideoSendCodecs
import io.ktor.client.webrtc.IosWebRtcEngine
import io.ktor.client.webrtc.WebRtc
import io.ktor.client.webrtc.WebRtcEngine
import io.ktor.client.webrtc.WebRtcPeerConnection
import io.ktor.client.webrtc.getNative
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import org.yapyap.transport.webrtc.types.SenderDegradation
import org.yapyap.transport.webrtc.types.SenderEncoding
import platform.Foundation.NSError
import platform.Foundation.NSNumber
import platform.Foundation.numberWithInt
import platform.Foundation.numberWithInteger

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
    val keep = when (encoding.keep) {
        SenderDegradation.FRAME_RATE -> RTCDegradationPreference.RTCDegradationPreferenceMaintainFramerate
        SenderDegradation.RESOLUTION -> RTCDegradationPreference.RTCDegradationPreferenceMaintainResolution
    }
    parameters.setDegradationPreference(NSNumber.numberWithInteger(keep.value))
    parameters.encodings.filterIsInstance<RTCRtpEncodingParameters>().firstOrNull()?.let {
        it.setMaxBitrateBps(NSNumber.numberWithInt(maxBitrateBps))
        it.setMaxFramerate(NSNumber.numberWithInt(encoding.maxFrameRate))
        // [SenderEncoding.maxSize] is the source's here: a limited one shrinks its frames itself (IosMediaNative).
    }
    native.setParameters(parameters)
    if (preferCodecs) orderCodecs(engine, connection.getNative(), native, encoding.codecs)
}

/** Orders the codecs of the transceiver that sends through [sender] (docs/modules/av/design.md §9). */
private fun orderCodecs(engine: WebRtcEngine, connection: RTCPeerConnection, sender: RTCRtpSender, preferred: List<String>) {
    val factory = checkNotNull((engine as IosWebRtcEngine).config.rtcFactory) {
        "Codec preferences need the engine's RTCPeerConnectionFactory"
    }
    val offered = yapVideoSendCodecs(factory).orEmpty().filterIsInstance<RTCRtpCodecCapability>()
    val transceiver = connection.transceivers.filterIsInstance<RTCRtpTransceiver>()
        .firstOrNull { it.sender().senderId() == sender.senderId() } ?: return
    memScoped {
        val refused = alloc<ObjCObjectVar<NSError?>>()
        val order = preferredCodecOrder(offered, preferred) { it.mimeType }
        check(transceiver.setCodecPreferences(order, refused.ptr)) {
            "The codec order was refused: ${refused.value?.localizedDescription}"
        }
    }
}
