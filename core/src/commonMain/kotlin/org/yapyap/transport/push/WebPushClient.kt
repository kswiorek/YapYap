package org.yapyap.transport.push

import org.yapyap.protocol.envelopes.PushTarget
import kotlin.time.Duration

/** The WebPush sender (RFC 8030): it posts an encrypted wake (RFC 8291) to a UnifiedPush distributor's endpoint. */
internal interface WebPushClient {
    /**
     * Wakes [target] at its endpoint, which keeps the wake for at most [ttl] while the device is offline. The request
     * carries no sender key (VAPID), since an endpoint tied to one would accept a single provider.
     *
     * Never throws for an HTTP or network failure; each one is a [PushSendResult].
     */
    suspend fun sendWake(
        target: PushTarget.UnifiedPush,
        ttl: Duration,
    ): PushSendResult
}
