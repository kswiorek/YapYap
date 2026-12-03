package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.*
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter

/** ICE candidate wire form inside a SIGNAL: `u16 midLength, mid, i32 mLineIndex, i32 sdpLength, sdp`. */
internal fun encodeIceCandidate(candidate: WebRtc.IceCandidate): ByteArray {
    val mid = candidate.sdpMid.encodeToByteArray()
    val sdp = candidate.candidate.encodeToByteArray()
    val writer = ByteWriter(2 + mid.size + 4 + 4 + sdp.size)
    writer.writeShort(mid.size)
    writer.writeBytes(mid)
    writer.writeInt(candidate.sdpMLineIndex)
    writer.writeInt(sdp.size)
    writer.writeBytes(sdp)
    return writer.toByteArray()
}

/** Null for a malformed candidate (it is dropped, as a refused one would be). */
internal fun decodeIceCandidate(bytes: ByteArray): WebRtc.IceCandidate? =
    try {
        val reader = ByteReader(bytes)
        val mid = reader.readBytes(reader.readShort()).decodeToString()
        val mLineIndex = reader.readInt()
        val sdpLength = reader.readInt()
        require(sdpLength >= 0) { "negative sdp length" }
        val sdp = reader.readBytes(sdpLength).decodeToString()
        reader.requireFullyRead()
        WebRtc.IceCandidate(candidate = sdp, sdpMid = mid, sdpMLineIndex = mLineIndex)
    } catch (e: Exception) {
        null
    }
