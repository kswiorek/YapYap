package org.yapyap.routing.push

import org.yapyap.protocol.PeerId

/** What a phone is woken for. It sets how fast the sender goes on; no one else learns it. */
internal enum class WakeKind { MESSAGE, CALL }

/** One wake under way: many messages to a phone are one. */
internal data class WakeKey(val phone: PeerId, val kind: WakeKind)

/** How a provider answers a request to wake a phone. */
internal enum class WakeAnswer {
    /** The push service accepted the push, now or within the coalescing window. */
    ACCEPTED,

    /** This provider can't wake that phone. */
    DECLINED,

    /** The push service failed for now; the next provider may do better, and this one later. */
    UNAVAILABLE,
}
