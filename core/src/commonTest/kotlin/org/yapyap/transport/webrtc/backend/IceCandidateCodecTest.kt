package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.*
import org.yapyap.protocol.ByteWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IceCandidateCodecTest {

    private fun candidate(sdp: String, mid: String = "0", mLineIndex: Int = 0) =
        WebRtc.IceCandidate(candidate = sdp, sdpMid = mid, sdpMLineIndex = mLineIndex)

    private fun wire(mid: String, mLineIndex: Int, sdpLength: Int, sdp: String): ByteArray {
        val midBytes = mid.encodeToByteArray()
        val sdpBytes = sdp.encodeToByteArray()
        val writer = ByteWriter(2 + midBytes.size + 4 + 4 + sdpBytes.size)
        writer.writeShort(midBytes.size)
        writer.writeBytes(midBytes)
        writer.writeInt(mLineIndex)
        writer.writeInt(sdpLength)
        writer.writeBytes(sdpBytes)
        return writer.toByteArray()
    }

    @Test
    fun roundTrip_preservesEveryField() {
        val original = candidate("candidate:1 1 udp 2122260223 192.0.2.1 54321 typ host", mid = "audio", mLineIndex = 3)

        assertEquals(original, decodeIceCandidate(encodeIceCandidate(original)))
    }

    @Test
    fun roundTrip_emptyMid() {
        val original = candidate("candidate:2 1 udp 1 192.0.2.2 1 typ host", mid = "")

        assertEquals(original, decodeIceCandidate(encodeIceCandidate(original)))
    }

    @Test
    fun roundTrip_longSdp() {
        val original = candidate("candidate:" + "x".repeat(20_000), mLineIndex = 1)

        assertEquals(original, decodeIceCandidate(encodeIceCandidate(original)))
    }

    @Test
    fun decode_truncatedInput_isNull() {
        val bytes = encodeIceCandidate(candidate("candidate:3 1 udp 1 192.0.2.3 1 typ host"))

        assertNull(decodeIceCandidate(bytes.copyOf(bytes.size - 1)))
        assertNull(decodeIceCandidate(bytes.copyOf(3)))
        assertNull(decodeIceCandidate(ByteArray(0)))
    }

    @Test
    fun decode_negativeSdpLength_isNull() {
        assertNull(decodeIceCandidate(wire("0", 0, sdpLength = -1, sdp = "abc")))
    }

    @Test
    fun decode_sdpLengthPastTheEnd_isNull() {
        assertNull(decodeIceCandidate(wire("0", 0, sdpLength = Int.MAX_VALUE, sdp = "abc")))
        assertNull(decodeIceCandidate(wire("0", 0, sdpLength = 4, sdp = "abc")))
    }

    @Test
    fun decode_trailingBytes_isNull() {
        val bytes = encodeIceCandidate(candidate("candidate:4 1 udp 1 192.0.2.4 1 typ host"))

        assertNull(decodeIceCandidate(bytes + byteArrayOf(0)))
    }
}
