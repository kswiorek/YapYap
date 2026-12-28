@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.transport.webrtc.backend

import WebRTC.RTCRtpTransceiver
import io.ktor.client.webrtc.WebRtcPeerConnection
import io.ktor.client.webrtc.getNative
import kotlinx.cinterop.ExperimentalForeignApi

internal actual fun receiverMid(connection: WebRtcPeerConnection, trackId: String): String? =
    connection.getNative().transceivers.filterIsInstance<RTCRtpTransceiver>()
        .firstOrNull { it.receiver().track()?.trackId() == trackId }?.mid()
