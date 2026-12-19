package org.yapyap.routing.push

import org.yapyap.transport.push.PushSendResult
import kotlin.time.Instant

// The router's push vocabulary (docs/mobile/push-notifications.md, P4).

/**
 * What this device's push gateway has forwarded since the node started, for diagnostics.
 *
 * @property forwarded wakes FCM or a WebPush endpoint accepted.
 * @property lastFailure the latest send that wasn't accepted, an unregistered target included. Like every
 *   [PushSendResult], it carries no token or endpoint.
 * @property lastFailureAt when [lastFailure] came back.
 */
internal data class PushGatewayStats(
    val forwarded: Long = 0,
    val lastFailure: PushSendResult? = null,
    val lastFailureAt: Instant? = null,
)
