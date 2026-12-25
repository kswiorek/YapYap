package org.yapyap.transport.push

import org.yapyap.protocol.envelopes.PushTarget
import kotlin.time.Duration

/**
 * Posts to the endpoints members publish: an encrypted wake (RFC 8030, RFC 8291) to a UnifiedPush distributor's, a bare
 * request to one that alerts its user.
 *
 * Neither ever throws for an HTTP or network failure; each one is a [PushSendResult].
 */
internal interface WebPushClient {
    /**
     * Wakes [target] at its endpoint, which keeps the wake for at most [ttl] while the device is offline. The request
     * carries no sender key (VAPID), since an endpoint tied to one would accept a single provider.
     */
    suspend fun sendWake(
        target: PushTarget.UnifiedPush,
        ttl: Duration,
    ): PushSendResult

    /** Has [target]'s endpoint show its notification. */
    suspend fun sendAlert(target: PushTarget.Alert): PushSendResult
}
