package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.WebRtc
import io.ktor.client.webrtc.WebRtcEngine
import io.ktor.client.webrtc.WebRtcPeerConnection
import org.yapyap.transport.webrtc.types.SenderEncoding

/** The least a crowded call's share of a budget may be, so a sender still moves (docs/av/design.md §9). */
private const val MIN_BUDGET_SHARE_BPS = 100_000

/**
 * The max bitrate of one connection's sender of [encoding] when the source goes to [connections] connections: the
 * encoding's own, or its share of the upload budget, never above the encoding's own and never below
 * [MIN_BUDGET_SHARE_BPS] for the share.
 */
internal fun perConnectionBitrate(encoding: SenderEncoding, connections: Int): Int {
    val budget = encoding.budgetBps ?: return encoding.maxBitrateBps
    if (connections <= 0) return encoding.maxBitrateBps
    return minOf(encoding.maxBitrateBps, maxOf(budget / connections, MIN_BUDGET_SHARE_BPS))
}

/**
 * Applies [encoding] to [sender] of [connection] (docs/av/design.md §9): the first encoding's max bitrate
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
