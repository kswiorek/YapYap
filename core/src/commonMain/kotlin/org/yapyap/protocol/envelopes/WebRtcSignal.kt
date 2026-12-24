package org.yapyap.protocol.envelopes

import org.yapyap.protocol.PeerId
import kotlin.jvm.JvmInline
import kotlin.uuid.Uuid

/**
 * One WebRTC signaling message (offer, answer, ICE, refusal) between two devices, before protection. It names
 * the sender's session ([sourceSession]) and the receiver's session it is meant for ([targetSession]); the
 * latter is null while the sender's session has not heard from the receiver (its first offer and the
 * candidates sent with it). The receiver drops or refuses a signal meant for a session it doesn't have
 * (docs/modules/webrtc-health.md §1).
 */
internal data class WebRtcSignal(
    val kind: WebRtcSignalKind,
    val source: PeerId,
    val target: PeerId,
    val sourceSession: WebRtcSessionId,
    val targetSession: WebRtcSessionId?,
    val payload: ByteArray,
)

internal enum class WebRtcSignalKind(val wireValue: Byte) {
    OFFER(1),
    ANSWER(2),
    ICE(3),

    /** The offer named a session the receiver doesn't have, or could not be applied: the offerer starts afresh. */
    REFUSAL(4);

    companion object {
        fun fromWireValue(value: Byte): WebRtcSignalKind =
            entries.firstOrNull { it.wireValue == value }
                ?: error("Unsupported WebRTC signal kind wire value: $value")
    }
}

/**
 * One side's WebRTC session with a peer, named in every signal. A version 7 UUID, so one device's ids order by
 * when it made them: a newer session of a peer's replaces the one paired with ours, an older one's offer is late.
 */
@JvmInline
internal value class WebRtcSessionId(val value: Uuid) : Comparable<WebRtcSessionId> {
    init {
        require((value.toByteArray()[6].toInt() shr 4) and 0x0f == 7) { "WebRTC session id must be a version 7 UUID" }
    }

    override fun compareTo(other: WebRtcSessionId): Int = value.compareTo(other.value)

    override fun toString(): String = value.toString()

    companion object {
        fun next(): WebRtcSessionId = WebRtcSessionId(Uuid.generateV7())
    }
}
