package org.yapyap.routing.router

import kotlin.time.Instant

// This device's push gateway as the router reports it (docs/modules/mobile/push-notifications.md §2).

/**
 * Why the push gateway's latest send wasn't accepted: the push service's answer, folded into the router's vocabulary
 * so no transport type reaches the orchestrator. Like every answer, it names no token or endpoint.
 */
public enum class PushGatewayFailure {
    /** The target's token or endpoint is no longer registered; the gateway skips it until its device publishes another. */
    TOKEN_UNREGISTERED,

    /** The push service refused the gateway's credentials: the service account. */
    AUTH_FAILED,

    /** The push service is rate-limiting the gateway. */
    QUOTA_EXCEEDED,

    /** The push service refused the request itself. */
    REJECTED,

    /** No answer, or a server error; the next wake tries again. */
    TRANSIENT_FAILURE,
}

/**
 * What this device's push gateway has forwarded since the node started, for diagnostics.
 *
 * @property forwarded wakes FCM or a WebPush endpoint accepted.
 * @property lastFailure the latest send that wasn't accepted, an unregistered target included.
 * @property lastFailureAt when [lastFailure] came back.
 */
public data class PushGatewayStats(
    public val forwarded: Long = 0,
    public val lastFailure: PushGatewayFailure? = null,
    public val lastFailureAt: Instant? = null,
)
