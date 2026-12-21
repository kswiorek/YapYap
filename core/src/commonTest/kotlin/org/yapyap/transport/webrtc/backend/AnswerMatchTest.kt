package org.yapyap.transport.webrtc.backend

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnswerMatchTest {
    private val application = """
        m=application 9 UDP/DTLS/SCTP webrtc-datachannel
        a=mid:0
    """.trimIndent()

    private val audio = """
        m=audio 9 UDP/TLS/RTP/SAVPF 111
        a=mid:1
    """.trimIndent()

    private val video = """
        m=video 9 UDP/TLS/RTP/SAVPF 96
        a=mid:2
    """.trimIndent()

    @Test
    fun answerMatchesOffer_sameSectionsInOrder_true() {
        val offer = listOf(application, audio, video).joinToString("\r\n")
        val answer = listOf(
            application.replace(" 9 ", " 0 "),
            audio,
            video.replace(" 9 ", " 0 "),
        ).joinToString("\r\n")
        assertTrue(answerMatchesOffer(offer, answer))
    }

    @Test
    fun answerMatchesOffer_missingAddedAudioSection_false() {
        val offer = listOf(application, audio).joinToString("\r\n")
        assertFalse(answerMatchesOffer(offer, application))
    }

    @Test
    fun answerMatchesOffer_sameKindsSwappedMids_false() {
        val offer = listOf(application, audio, video).joinToString("\r\n")
        val swapped = listOf(application, video.replace("a=mid:2", "a=mid:1"), audio.replace("a=mid:1", "a=mid:2"))
            .joinToString("\r\n")
        assertFalse(answerMatchesOffer(offer, swapped))
    }

    @Test
    fun answerMatchesOffer_missingMidInAnswer_comparesKinds() {
        val offer = listOf(application, audio).joinToString("\r\n")
        val noMids = listOf(application, audio)
            .map { section -> section.lineSequence().filterNot { it.startsWith("a=mid:") }.joinToString("\r\n") }
            .joinToString("\r\n")
        assertTrue(answerMatchesOffer(offer, noMids))
    }

    @Test
    fun answerMatchesOffer_noLocalOffer_true() {
        assertTrue(answerMatchesOffer(null, application))
    }
}
