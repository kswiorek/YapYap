package org.yapyap.transport.push

import org.yapyap.protocol.envelopes.PushTarget
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/** FCM's longest `android.ttl`: four weeks, also its default. */
internal val FCM_MAX_TTL: Duration = 28.days

/**
 * The push gateway's FCM sender (HTTP v1). It signs in as the gateway's own service account and sends a
 * high-priority data-only wake, so no Google SDK is involved.
 */
internal interface FcmClient {
    /**
     * Wakes [target] under its own Firebase project, signed in as [account]: a service account of that project, or one
     * of another project that its owner gave the role to. FCM keeps the wake for at most [ttl] while
     * the device is offline (at most [FCM_MAX_TTL]).
     *
     * Never throws for an HTTP or network failure; each one is a [PushSendResult].
     */
    suspend fun sendWake(
        account: FcmServiceAccount,
        target: PushTarget.Fcm,
        ttl: Duration,
    ): PushSendResult

    /**
     * Asks FCM whether [account] may send for [projectId], without sending anything (`validate_only`):
     * [PushSendResult.Delivered] when it may.
     */
    suspend fun checkAccess(account: FcmServiceAccount, projectId: String): PushSendResult
}
