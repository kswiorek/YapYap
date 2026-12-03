package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.transport.webrtc.types.WebRtcReachability
import kotlin.time.Duration

/**
 * The local reachability probe: a throwaway connection on [engine] gathers its ICE candidates against
 * [iceServers] for at most [timeout] (what arrived by then counts), and [classifyCandidates] reads them.
 * The connection never talks to a peer.
 */
internal suspend fun probeReachability(
    engine: WebRtcEngine,
    iceServers: List<WebRtc.IceServer>,
    timeout: Duration,
): WebRtcReachability {
    val pc = engine.createPeerConnection {
        this.iceServers = iceServers
        // Read from the replay once gathering ends: deep enough for every candidate of one connection.
        iceCandidatesReplay = CANDIDATE_REPLAY
    }
    try {
        // A data channel gives the offer a section to gather candidates for.
        val channel = pc.createDataChannel("yapyap-probe")
        try {
            pc.setLocalDescription(pc.createOffer())
            withTimeoutOrNull(timeout) { pc.iceGatheringState.first { it == WebRtc.IceGatheringState.COMPLETE } }
            return classifyCandidates(pc.iceCandidates.replayCache.map { it.candidate })
        } finally {
            channel.close()
        }
    } finally {
        pc.close()
    }
}

/**
 * Reads gathered candidate lines (`candidate:<foundation> <component> <protocol> <priority> <address> <port>
 * typ <type> [raddr <address> rport <port>] …`). A symmetric NAT shows as one local socket (the `raddr`/`rport`
 * base) mapped to more than one public port: the stack drops a reflexive candidate equal to one it already has,
 * so a second mapping for the same base means two STUN servers saw different ports. A reflexive candidate
 * without a base cannot be grouped and never counts towards that.
 */
internal fun classifyCandidates(lines: Collection<String>): WebRtcReachability {
    val candidates = lines.mapNotNull(::parseCandidate)
    val reflexive = candidates.filter { it.type == "srflx" && it.protocol == "udp" }
    val withBase = reflexive.filter { it.base != null }
    return WebRtcReachability(
        host = candidates.any { it.type == "host" },
        reflexive = reflexive.isNotEmpty(),
        symmetricNat = withBase.groupBy { it.base }.values.any { group -> group.map { it.mapped }.distinct().size > 1 },
        relay = candidates.any { it.type == "relay" },
    )
}

private data class Candidate(val protocol: String, val type: String, val mapped: String, val base: String?)

private fun parseCandidate(line: String): Candidate? {
    val tokens = line.removePrefix("a=").trim().split(' ').filter { it.isNotEmpty() }
    if (tokens.size < 8 || !tokens[0].startsWith("candidate:")) return null
    fun after(key: String): String? =
        tokens.indexOf(key).takeIf { it >= 0 && it + 1 < tokens.size }?.let { tokens[it + 1] }

    val type = after("typ") ?: return null
    val raddr = after("raddr")
    val rport = after("rport")
    return Candidate(
        protocol = tokens[2].lowercase(),
        type = type,
        mapped = "${tokens[4]}:${tokens[5]}",
        base = if (raddr != null && rport != null) "$raddr:$rport" else null,
    )
}

private const val CANDIDATE_REPLAY = 256
