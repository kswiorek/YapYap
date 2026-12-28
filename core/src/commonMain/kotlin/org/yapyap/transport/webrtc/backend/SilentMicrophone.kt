package org.yapyap.transport.webrtc.backend

import org.yapyap.protocol.envelopes.SourceKind

/**
 * [sdp] with Opus told to skip silence (`usedtx`, RFC 7587) where a microphone is sent: muted, or with its voice gate
 * closed, it then costs a packet every 400 ms instead of 50 a second (docs/modules/av/design.md §9). A screen share's sound
 * is left alone, as Opus takes the quiet end of a note for silence too.
 *
 * In a description the parameter is a wish for what its owner receives, so [sender] is the other side's description, which
 * names the track sent in each section; null when there is none yet. Ours carries the wish to the peer, and the peer's gets
 * it before we apply it, so neither side sends silence whichever of them knows of this.
 */
internal fun withSilentMicrophoneSkipped(sdp: String, sender: String?): String {
    if (sender == null) return sdp
    val microphones = mediaSections(sender).filter { it.trackId == SourceKind.MIC.trackId }.mapNotNull { it.mid }
    val sections = mediaSections(sdp)
    val head = sdp.dropLast(sections.sumOf { it.text.length })
    return head + sections.joinToString("") { section ->
        val opus = if (section.mid in microphones) OPUS_PAYLOAD.find(section.text)?.groupValues?.get(1) else null
        if (opus == null) {
            section.text
        } else {
            section.text.replace(Regex("(?m)^a=fmtp:$opus (?!.*usedtx=)[^\r\n]*")) { "${it.value};usedtx=1" }
        }
    }
}

private val OPUS_PAYLOAD = Regex("(?m)^a=rtpmap:(\\d+) opus/", RegexOption.IGNORE_CASE)
