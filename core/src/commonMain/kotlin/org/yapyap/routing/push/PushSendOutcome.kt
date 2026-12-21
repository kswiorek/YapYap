package org.yapyap.routing.push

import org.yapyap.routing.router.PushGatewayFailure
import org.yapyap.transport.push.PushSendResult

/** How the push paths read one send: accepted, the target is now stale, or a gateway failure to report. */
internal data class PushSendOutcome(
    val delivered: Boolean,
    val stale: Boolean,
    val failure: PushGatewayFailure?,
)

/** The one interpretation of a [PushSendResult] shared by the dispatcher and the gateway. */
internal fun pushSendOutcomeOf(result: PushSendResult): PushSendOutcome = when (result) {
    PushSendResult.Delivered -> PushSendOutcome(delivered = true, stale = false, failure = null)
    PushSendResult.TokenUnregistered ->
        PushSendOutcome(delivered = false, stale = true, failure = PushGatewayFailure.TOKEN_UNREGISTERED)

    PushSendResult.AuthFailed ->
        PushSendOutcome(delivered = false, stale = false, failure = PushGatewayFailure.AUTH_FAILED)

    PushSendResult.QuotaExceeded ->
        PushSendOutcome(delivered = false, stale = false, failure = PushGatewayFailure.QUOTA_EXCEEDED)

    is PushSendResult.Rejected ->
        PushSendOutcome(delivered = false, stale = false, failure = PushGatewayFailure.REJECTED)

    is PushSendResult.TransientFailure ->
        PushSendOutcome(delivered = false, stale = false, failure = PushGatewayFailure.TRANSIENT_FAILURE)
}
