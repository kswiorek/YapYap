package org.yapyap.transport.webrtc.backend

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SenderTrackIdTest {
    private val sdp = listOf(
        "v=0",
        "o=- 1 2 IN IP4 127.0.0.1",
        "s=-",
        "t=0 0",
        "a=group:BUNDLE 0 1 2",
        "m=application 9 UDP/DTLS/SCTP webrtc-datachannel",
        "a=mid:0",
        "m=audio 9 UDP/TLS/RTP/SAVPF 111",
        "a=mid:1",
        "a=msid:- mic",
        "a=sendrecv",
        "m=video 9 UDP/TLS/RTP/SAVPF 96",
        "a=msid:stream-1 camera",
        "a=mid:2",
    ).joinToString("\r\n", postfix = "\r\n")

    @Test
    fun msidTrackId_audioSection_returnsSenderTrack() = assertEquals("mic", msidTrackId(sdp, "1"))

    @Test
    fun msidTrackId_lastSectionMsidBeforeMid_returnsSenderTrack() = assertEquals("camera", msidTrackId(sdp, "2"))

    @Test
    fun msidTrackId_sectionWithoutMsid_returnsNull() = assertNull(msidTrackId(sdp, "0"))

    @Test
    fun msidTrackId_unknownMid_returnsNull() = assertNull(msidTrackId(sdp, "7"))

    @Test
    fun msidTrackId_lineFeedsOnly_returnsSenderTrack() =
        assertEquals("mic", msidTrackId(sdp.replace("\r\n", "\n"), "1"))
}
