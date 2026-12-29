package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.WebRtc
import io.ktor.client.webrtc.WebRtcEngine
import io.ktor.client.webrtc.WebRtcPeerConnection
import org.yapyap.transport.webrtc.types.SenderEncoding

/**
 * The max bitrate of one sender of [encoding] when [senders] of them send video, over every connection: the lower of the
 * encoding's own, which a viewer's limit may have brought down, and its share of the upload budget [budgetBps], if any.
 * Never under [minBps], also where a viewer's limit asks for less: libwebrtc sends no video in less.
 */
internal fun bitrateShare(encoding: SenderEncoding, budgetBps: Int?, senders: Int, minBps: Int): Int {
    val share = budgetBps?.takeIf { senders > 0 }?.let { it / senders } ?: Int.MAX_VALUE
    return minOf(encoding.maxBitrateBps, share).coerceAtLeast(minBps)
}

/**
 * Applies [encoding] to [sender] of [connection] (docs/modules/av/design.md §9.3): the first encoding's max bitrate
 * [maxBitrateBps] and frame rate, and the degradation preference. With [preferCodecs], also the codec preferences
 * of its transceiver; call that only right after the track is added, before negotiation. Failures throw; the
 * caller logs them.
 */
internal expect fun tuneSender(
    engine: WebRtcEngine,
    connection: WebRtcPeerConnection,
    sender: WebRtc.RtpSender,
    encoding: SenderEncoding,
    maxBitrateBps: Int,
    preferCodecs: Boolean,
)

/**
 * [offered] in the order to negotiate: those whose mime type is in [preferred] first, in that order, then every
 * other one in its own order. Mime types compare case-insensitively.
 */
internal fun <T> preferredCodecOrder(offered: List<T>, preferred: List<String>, mimeTypeOf: (T) -> String?): List<T> {
    val rank = HashMap<String, Int>()
    preferred.forEachIndexed { index, mime -> rank.getOrPut(mime.lowercase()) { index } }
    val rankOf = { codec: T -> mimeTypeOf(codec)?.lowercase()?.let { rank[it] } }
    val ranked = offered.filter { rankOf(it) != null }.sortedBy { rankOf(it) }
    return ranked + offered.filter { rankOf(it) == null }
}
