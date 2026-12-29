package org.yapyap.transport.webrtc.backend

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal data class WebRtcIceServerConfig(
    val urls: List<String>,
    val username: String? = null,
    val password: String? = null,
) {
    init {
        require(urls.isNotEmpty()) { "WebRTC ICE server urls must not be empty" }
    }
}

/**
 * The largest single data-channel message: the SCTP stack delivers up to ~256 KiB (250 KiB measured). A protocol
 * constant, not config, like [org.yapyap.transport.tor.backend.TOR_MAX_PAYLOAD_BYTES]: the file sizes chain from it.
 */
internal const val WEBRTC_MAX_PAYLOAD_BYTES: Int = 250 * 1024

internal data class WebRtcBackendConfig(
    val iceServers: List<WebRtcIceServerConfig> = listOf(
        WebRtcIceServerConfig(urls = listOf("stun:stun.l.google.com:19302")),
        WebRtcIceServerConfig(urls = listOf("stun:stun1.l.google.com:19302")),
    ),
    val channelOpenTimeout: Duration = 30.seconds,
    val drainChannelTimeout: Duration = 5.seconds,
    /** How long a connection may stay DISCONNECTED before the backend restarts its ICE. */
    val disconnectedGrace: Duration = 5.seconds,
    /**
     * How long a local offer (a session's first, or a renegotiation's) waits for its answer before the session
     * fails, so that the next open builds a fresh one: an offer lost on the way is never answered. Shorter than the
     * router's `sessionAwaitTimeout` (checked in `wiring/ConfigInvariants`), so a link open that times out finds its
     * session already failed. The measured answer times behind it are in docs/modules/webrtc-health.md §1.
     */
    val answerTimeout: Duration = 40.seconds,
    /** How long ICE candidates that arrived before their offer are kept for the session it creates. */
    val earlyIceWindow: Duration = 30.seconds,
    /** At most this many early candidates are kept per peer (the newest). */
    val earlyIceMaxPerPeer: Int = 32,
    /** How often the reachability probe re-runs when no network change asks for it sooner. */
    val reachabilityProbeInterval: Duration = 10.minutes,
    /** How long one probe gathers candidates; what arrived by then counts. */
    val reachabilityProbeTimeout: Duration = 10.seconds,
    /**
     * Replay depth of a connection's data channel and ICE candidate events, which are emitted without suspending: deep
     * enough that a busy collector loses none. Read when a connection is built.
     */
    val eventReplayDepth: Int = 256,
    /** How often a file channel's backpressure wait re-reads the live buffered amount between events. */
    val bufferedAmountRecheck: Duration = 250.milliseconds,
    /** The least one video is held to, whatever limit asks for less: libwebrtc's own least (docs/modules/av/design.md §9.4). */
    val minVideoBitrateBps: Int = 30_000,
) {
    init {
        require(answerTimeout > Duration.ZERO) { "answerTimeout must be > 0" }
        require(eventReplayDepth > 0) { "eventReplayDepth must be > 0" }
        require(bufferedAmountRecheck > Duration.ZERO) { "bufferedAmountRecheck must be > 0" }
        require(minVideoBitrateBps > 0) { "minVideoBitrateBps must be > 0" }
    }
}
