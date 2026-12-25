package org.yapyap.transport.tor

import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.transport.session.SessionPhase
import org.yapyap.transport.session.SessionStatus
import kotlin.jvm.JvmInline

internal data class TorIncomingFrame(
    val source: TorEndpoint,
    val payload: ByteArray,
)

/**
 * @param source the endpoint the packet arrived from: the onion we dialed (session we opened),
 *   or the endpoint the dialer claims (a stream someone else opened, or an older build's
 *   one-shot frame).
 * @param link the open stream it arrived on, null for one-shot frames. Replies sent with
 *   `via = link` go back to whoever actually sent the packet, without a new dial.
 */
internal data class TorIncomingEnvelope(
    val source: TorEndpoint,
    val envelope: BinaryEnvelope,
    val link: TorLinkId? = null,
)

/** Identifies one open Tor stream (either direction) for the life of the transport. */
@JvmInline
internal value class TorLinkId(val value: Long)

/** Last-known session state for one onion endpoint (see [SessionStatus] for the contract). */
internal data class TorSessionState(
    val endpoint: TorEndpoint,
    override val phase: SessionPhase,
    override val reason: String? = null,
    override val connection: Long = 0,
) : SessionStatus {
    companion object {
        /** [reason] when the dial failed because Tor found no descriptor for the onion. */
        const val REASON_ONION_NOT_FOUND: String = "onion-not-found"

        /** [reason] when the dial ran out its budget. */
        const val REASON_DIAL_TIMED_OUT: String = "dial-timed-out"

        /** The [reason]s of a dial that may have failed only because Tor remembers an old lookup of an onion that is up. */
        val STALE_LOOKUP_REASONS: Set<String> = setOf(REASON_ONION_NOT_FOUND, REASON_DIAL_TIMED_OUT)
    }
}
