package org.yapyap.transport.webrtc.backend

import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.transport.webrtc.types.VoiceLimit

/**
 * [sdp] with Opus told how a microphone is sent (docs/modules/av/design.md §9.7): silence is skipped (`usedtx`, RFC 7587), so
 * muted, or with its voice gate closed, it costs a packet every 400 ms instead of 50 a second, and the voice stays within
 * [limit], if there is one (`maxaveragebitrate`, `ptime`). What [sdp] asks for already stays where it is less. A screen
 * share's sound is left alone: Opus takes the quiet end of a note for silence too, and music needs the bitrate.
 *
 * In a description these are wishes for what its owner receives, so [sender] is the other side's description, which
 * names the track sent in each section; null when there is none yet. Ours carries them to the peer, and the peer's gets
 * them before we apply it, so they hold in both directions whichever side knows of them.
 */
internal fun withMicrophoneTuned(sdp: String, sender: String?, limit: VoiceLimit?): String {
    if (sender == null) return sdp
    val microphones = mediaSections(sender).filter(::isMicrophone).mapNotNull { it.mid }
    return mediaSections(sdp).filter { it.mid in microphones }.fold(sdp) { whole, section ->
        val opus = OPUS_PAYLOAD.find(section.text)?.groupValues?.get(1)
        if (opus == null) whole else whole.replace(section.text, tuned(section.text, opus, limit))
    }
}

/** Whether [sdp]'s owner sends a microphone. */
internal fun sendsMicrophone(sdp: String): Boolean = mediaSections(sdp).any(::isMicrophone)

private fun isMicrophone(section: MediaSection): Boolean = section.trackId == SourceKind.MIC.trackId

private fun tuned(section: String, opus: String, limit: VoiceLimit?): String {
    val asked = PACKET_TIME.find(section)?.groupValues?.get(1)?.toLongOrNull() ?: 0
    val packet = limit?.let { maxOf(asked, it.packet.inWholeMilliseconds) }
    val parameters = "a=fmtp:$opus "
    val codec = "a=rtpmap:$opus "
    return buildList {
        for (line in section.split('\n')) {
            when {
                line.startsWith(parameters) -> {
                    val end = if (line.endsWith('\r')) "\r" else ""
                    val values = line.removePrefix(parameters).removeSuffix(end).split(';')
                    add(parameters + withVoiceParameters(values, limit).joinToString(";") + end)
                }

                // Said once, right after the codec.
                packet != null && line.startsWith(PACKET_TIME_LINE) -> Unit
                packet != null && line.startsWith(codec) -> {
                    add(line)
                    add("$PACKET_TIME_LINE$packet\r")
                }

                else -> add(line)
            }
        }
    }.joinToString("\n")
}

private fun withVoiceParameters(parameters: List<String>, limit: VoiceLimit?): List<String> {
    val silence = if (parameters.any { it.trim().startsWith("usedtx=") }) parameters else parameters + "usedtx=1"
    if (limit == null) return silence
    val (bitrates, rest) = silence.partition { it.trim().startsWith(MAX_BITRATE) }
    val asked = bitrates.firstNotNullOfOrNull { it.trim().removePrefix(MAX_BITRATE).toIntOrNull() }
    return rest + "$MAX_BITRATE${minOf(asked ?: Int.MAX_VALUE, limit.maxBitrateBps)}"
}

private const val MAX_BITRATE = "maxaveragebitrate="
private val OPUS_PAYLOAD = Regex("(?m)^a=rtpmap:(\\d+) opus/", RegexOption.IGNORE_CASE)
private const val PACKET_TIME_LINE = "a=ptime:"
private val PACKET_TIME = Regex("(?m)^$PACKET_TIME_LINE(\\d+)")
