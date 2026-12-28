package org.yapyap.transport.webrtc.backend

import kotlin.test.Test
import kotlin.test.assertEquals

class SilentMicrophoneTest {

    private fun sdp(vararg lines: String) = lines.joinToString("") { "$it\r\n" }

    private fun audio(mid: Int, track: String?, opus: String = "minptime=10;useinbandfec=1") = sdp(
        *listOfNotNull(
            "m=audio 9 UDP/TLS/RTP/SAVPF 111 63",
            "a=mid:$mid",
            track?.let { "a=msid:- $it" },
            "a=rtpmap:111 opus/48000/2",
            "a=fmtp:111 $opus",
            "a=rtpmap:63 red/48000/2",
            "a=fmtp:63 111/111",
        ).toTypedArray(),
    )

    private val head = sdp("v=0", "o=- 1 2 IN IP4 127.0.0.1", "s=-", "a=group:BUNDLE 0 1 2")
    private val data = sdp("m=application 9 UDP/DTLS/SCTP webrtc-datachannel", "a=mid:0")
    private val skipping = "minptime=10;useinbandfec=1;usedtx=1"

    @Test
    fun withSilentMicrophoneSkipped_senderHasMicrophoneAndScreenSound_onlyTheMicrophonesSection() {
        val sender = head + data + audio(1, "mic") + audio(2, "screen-audio")

        assertEquals(
            head + data + audio(1, null, skipping) + audio(2, null),
            withSilentMicrophoneSkipped(head + data + audio(1, null) + audio(2, null), sender),
        )
    }

    @Test
    fun withSilentMicrophoneSkipped_descriptionsOwnMicrophone_isNotTheSenders() {
        val offer = head + data + audio(1, "mic")

        assertEquals(offer, withSilentMicrophoneSkipped(offer, sender = head + data))
        assertEquals(offer, withSilentMicrophoneSkipped(offer, sender = null))
    }

    @Test
    fun withSilentMicrophoneSkipped_alreadyNamed_leftAsItIs() {
        for (named in listOf(skipping, "minptime=10;usedtx=0")) {
            val description = head + data + audio(1, null, named)

            assertEquals(description, withSilentMicrophoneSkipped(description, sender = head + data + audio(1, "mic")))
        }
    }
}
