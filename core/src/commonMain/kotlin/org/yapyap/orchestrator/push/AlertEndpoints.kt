package org.yapyap.orchestrator.push

import org.yapyap.protocol.envelopes.PushTarget

/**
 * Endpoints that show their user a notification instead of waking YapYap
 * ([PushTarget.UnifiedPush.alertsOnly], docs/modules/mobile/push-notifications.md §2.2). The orchestrator can't import the
 * transport layer that pushes to them, so the composition root implements this port. Nothing returned or thrown
 * quotes an endpoint.
 */
internal interface AlertEndpoints {
    /**
     * A target for [endpointUrl], which carries the mark already.
     *
     * @throws IllegalArgumentException when the endpoint is not https or too long.
     */
    suspend fun targetFor(endpointUrl: String): PushTarget.UnifiedPush

    /** Has [target] show a notification now, with the request the forwarding devices send. */
    suspend fun tryOut(target: PushTarget.UnifiedPush): AlertEndpointAnswer
}

internal enum class AlertEndpointAnswer {
    ACCEPTED,

    /** Its server refused the push: it knows no such device, or takes no such request; or it is not on the public internet. */
    REFUSED,

    /** Its server didn't answer, or can't push now, so nothing is known. */
    UNKNOWN,
}
