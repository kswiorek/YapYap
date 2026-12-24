package org.yapyap.transport.webrtc.stats

import io.ktor.client.webrtc.WebRtc
import org.yapyap.transport.webrtc.types.WebRtcCandidatePairStats
import org.yapyap.transport.webrtc.types.WebRtcCandidateType
import org.yapyap.transport.webrtc.types.WebRtcConnectionStats
import org.yapyap.transport.webrtc.types.WebRtcInboundRtpStats
import org.yapyap.transport.webrtc.types.WebRtcMediaKind
import org.yapyap.transport.webrtc.types.WebRtcMediaSourceStats
import org.yapyap.transport.webrtc.types.WebRtcOutboundRtpStats
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Reads the engine's statistics (`WebRtc.Stats`, untyped maps named as in the W3C webrtc-stats spec) into
 * [WebRtcConnectionStats] (docs/modules/webrtc-health.md §3). Every non-web engine runs libwebrtc, so the names match
 * across platforms; the value types do not (a counter may arrive as a Long, an Int or a BigInteger), so every
 * number is read as a [Number]. A missing or malformed field reads as null (or zero for a counter), and an entry
 * of an unknown media kind is skipped: statistics are advice, never a reason to fail.
 */
internal object WebRtcStatsParser {
    fun parse(stats: List<WebRtc.Stats>): WebRtcConnectionStats {
        val byId = stats.associateBy { it.id }
        val outbound = stats.filter { it.type == OUTBOUND_RTP }
        val remoteInboundFor = stats.filter { it.type == REMOTE_INBOUND_RTP }
            .mapNotNull { report -> report.string("localId")?.let { it to report } }
            .toMap()
        return WebRtcConnectionStats(
            selectedPair = selectedPair(stats, byId),
            inbound = stats.filter { it.type == INBOUND_RTP }.mapNotNull { it.inbound() },
            outbound = outbound.mapNotNull { it.outbound(remoteInboundFor[it.id]) },
            sources = stats.filter { it.type == MEDIA_SOURCE }.mapNotNull { it.source() },
        )
    }

    /**
     * The transport names its selected pair; an engine that does not marks it on the pair itself
     * (`selected`), or as the nominated pair that succeeded.
     */
    private fun selectedPair(stats: List<WebRtc.Stats>, byId: Map<String, WebRtc.Stats>): WebRtcCandidatePairStats? {
        val pairs = stats.filter { it.type == CANDIDATE_PAIR }
        val pair = stats.filter { it.type == TRANSPORT }
            .firstNotNullOfOrNull { transport -> transport.string("selectedCandidatePairId")?.let { byId[it] } }
            ?: pairs.firstOrNull { it.boolean("selected") == true }
            ?: pairs.firstOrNull { it.boolean("nominated") == true && it.string("state") == "succeeded" }
            ?: return null
        return WebRtcCandidatePairStats(
            local = pair.string("localCandidateId")?.let { byId[it] }?.candidateType(),
            remote = pair.string("remoteCandidateId")?.let { byId[it] }?.candidateType(),
            roundTrip = pair.seconds("currentRoundTripTime"),
            availableOutgoingBitrate = pair.number("availableOutgoingBitrate")?.toLong(),
        )
    }

    private fun WebRtc.Stats.inbound(): WebRtcInboundRtpStats? {
        val kind = kind() ?: return null
        return WebRtcInboundRtpStats(
            kind = kind,
            trackId = string("trackIdentifier"),
            mid = string("mid"),
            packetsReceived = counter("packetsReceived"),
            packetsLost = counter("packetsLost"),
            audioLevel = if (kind == WebRtcMediaKind.AUDIO) fraction("audioLevel") else null,
        )
    }

    private fun WebRtc.Stats.outbound(remoteInbound: WebRtc.Stats?): WebRtcOutboundRtpStats? {
        val kind = kind() ?: return null
        return WebRtcOutboundRtpStats(
            kind = kind,
            mid = string("mid"),
            packetsSent = counter("packetsSent"),
            remoteFractionLost = remoteInbound?.fraction("fractionLost"),
            remoteRoundTrip = remoteInbound?.seconds("roundTripTime"),
        )
    }

    private fun WebRtc.Stats.source(): WebRtcMediaSourceStats? {
        val kind = kind() ?: return null
        return WebRtcMediaSourceStats(
            kind = kind,
            trackId = string("trackIdentifier"),
            audioLevel = if (kind == WebRtcMediaKind.AUDIO) fraction("audioLevel") else null,
        )
    }

    private fun WebRtc.Stats.candidateType(): WebRtcCandidateType? = when (string("candidateType")) {
        "host" -> WebRtcCandidateType.HOST
        "srflx" -> WebRtcCandidateType.SERVER_REFLEXIVE
        "prflx" -> WebRtcCandidateType.PEER_REFLEXIVE
        "relay" -> WebRtcCandidateType.RELAY
        else -> null
    }

    private fun WebRtc.Stats.kind(): WebRtcMediaKind? = when (string("kind")) {
        "audio" -> WebRtcMediaKind.AUDIO
        "video" -> WebRtcMediaKind.VIDEO
        else -> null
    }

    private fun WebRtc.Stats.string(key: String): String? = props[key] as? String
    private fun WebRtc.Stats.boolean(key: String): Boolean? = props[key] as? Boolean
    private fun WebRtc.Stats.number(key: String): Number? = props[key] as? Number

    /** A value the spec bounds to 0.0–1.0; anything else (engines report NaN) reads as null. */
    private fun WebRtc.Stats.fraction(key: String): Double? = number(key)?.toDouble()?.takeIf { it in 0.0..1.0 }

    /** A cumulative counter; absent before the first packet. */
    private fun WebRtc.Stats.counter(key: String): Long = number(key)?.toLong() ?: 0

    /** A duration the spec gives in seconds; a negative or non-finite value (engines report NaN) reads as null. */
    private fun WebRtc.Stats.seconds(key: String): Duration? =
        number(key)?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 }?.seconds

    private const val TRANSPORT = "transport"
    private const val CANDIDATE_PAIR = "candidate-pair"
    private const val INBOUND_RTP = "inbound-rtp"
    private const val OUTBOUND_RTP = "outbound-rtp"
    private const val REMOTE_INBOUND_RTP = "remote-inbound-rtp"
    private const val MEDIA_SOURCE = "media-source"
}
