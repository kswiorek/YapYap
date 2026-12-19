package org.yapyap.transport.push

import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.PushWakeUrgency
import kotlin.time.Duration

/**
 * The WebPush sender (RFC 8030): it posts an encrypted wake (RFC 8291) to a UnifiedPush distributor's endpoint. A
 * sender uses it directly for a target that names no gateway, and a push gateway for one that names it.
 */
internal interface WebPushClient {
    /**
     * Wakes [target] for [urgency] at its endpoint, which keeps the wake for at most [ttl] while the device is
     * offline. With [vapid] the request carries the gateway's VAPID token (RFC 8292), which a `v2` endpoint
     * requires. Without it the request carries none, which VAPID-less endpoints (ntfy, NextPush, Sunup's `v1`)
     * accept.
     *
     * Never throws for an HTTP or network failure; each one is a [PushSendResult].
     */
    suspend fun sendWake(
        target: PushTarget.UnifiedPush,
        urgency: PushWakeUrgency,
        ttl: Duration,
        vapid: VapidKeyPair?,
    ): PushSendResult
}
