package org.yapyap.transport.webrtc.backend

import org.yapyap.transport.webrtc.types.VoiceLimit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class MicrophoneTuningTest {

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
    private val limit = VoiceLimit(16_000, 60.milliseconds)

    @Test
    fun withMicrophoneTuned_senderHasMicrophoneAndScreenSound_onlyTheMicrophonesSection() {
        val sender = head + data + audio(1, "mic") + audio(2, "screen-audio")

        assertEquals(
            head + data + audio(1, null, skipping) + audio(2, null),
            withMicrophoneTuned(head + data + audio(1, null) + audio(2, null), sender, limit = null),
        )
    }

    @Test
    fun withMicrophoneTuned_descriptionsOwnMicrophone_isNotTheSenders() {
        val offer = head + data + audio(1, "mic")

        assertEquals(offer, withMicrophoneTuned(offer, sender = head + data, limit))
        assertEquals(offer, withMicrophoneTuned(offer, sender = null, limit))
    }

    @Test
    fun withMicrophoneTuned_alreadyNamed_leftAsItIs() {
        for (named in listOf(skipping, "minptime=10;usedtx=0")) {
            val description = head + data + audio(1, null, named)

            assertEquals(description, withMicrophoneTuned(description, sender = head + data + audio(1, "mic"), limit = null))
        }
    }

    /** The microphone's section held to [limit], given what it already asked for. */
    private fun limited(opus: String, packet: String = ""): String {
        val section = audio(1, null, opus).replace("a=fmtp:111", "${packet}a=fmtp:111")
        return withMicrophoneTuned(head + data + section, sender = head + data + audio(1, "mic"), limit)
    }

    @Test
    fun withMicrophoneTuned_limit_asksForItsBitrateAndPackets() {
        val asked = audio(1, null, "$skipping;maxaveragebitrate=16000").replace("a=fmtp:111", "a=ptime:60\r\na=fmtp:111")

        assertEquals(head + data + asked, limited("minptime=10;useinbandfec=1"))
    }

    @Test
    fun withMicrophoneTuned_limitBesideTheOtherSides_keepsWhatIsLess() {
        val less = limited("minptime=10;maxaveragebitrate=8000", "a=ptime:120\r\n")
        val more = limited("minptime=10;maxaveragebitrate=32000", "a=ptime:20\r\n")

        assertEquals(listOf("8000", "120"), listOf(asked(less, "maxaveragebitrate="), asked(less, "a=ptime:")))
        assertEquals(listOf("16000", "60"), listOf(asked(more, "maxaveragebitrate="), asked(more, "a=ptime:")))
    }

    /** What the one [name] in [sdp] says; fails when it is there twice. */
    private fun asked(sdp: String, name: String): String = Regex("$name(\\d+)").findAll(sdp).single().groupValues[1]

    @Test
    fun sendsMicrophone_onlyTheOwnersOwnTrackCounts() {
        assertTrue(sendsMicrophone(head + data + audio(1, "screen-audio") + audio(2, "mic")))
        assertFalse(sendsMicrophone(head + data + audio(1, null) + audio(2, "screen-audio")))
    }
}
