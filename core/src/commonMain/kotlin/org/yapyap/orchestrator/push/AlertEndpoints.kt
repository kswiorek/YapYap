package org.yapyap.orchestrator.push

import org.yapyap.protocol.envelopes.PushTarget

/**
 * Endpoints that show their user a notification instead of waking YapYap ([PushTarget.Alert],
 * docs/modules/mobile/push-notifications.md §2.2). The orchestrator can't import the transport layer that posts to them,
 * so the composition root implements this port. Nothing returned or thrown quotes an endpoint.
 */
internal interface AlertEndpoints {
    /** Has [target] show a notification now, with the request the forwarding devices send. */
    suspend fun tryOut(target: PushTarget.Alert): AlertEndpointAnswer
}

internal enum class AlertEndpointAnswer {
    ACCEPTED,

    /** Its server refused the push: it knows no such device, or takes no such request; or it is not on the public internet. */
    REFUSED,

    /** Its server didn't answer, or can't push now, so nothing is known. */
    UNKNOWN,
}
