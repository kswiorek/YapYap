package org.yapyap.wiring

import org.yapyap.orchestrator.push.AlertEndpointAnswer
import org.yapyap.orchestrator.push.AlertEndpoints
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.transport.push.PushSendResult
import org.yapyap.transport.push.WebPushClient

/** Tries endpoints out through [webPush], the sender the forwarding devices use. */
internal class DefaultAlertEndpoints(private val webPush: WebPushClient) : AlertEndpoints {
    override suspend fun tryOut(target: PushTarget.Alert): AlertEndpointAnswer =
        when (webPush.sendAlert(target)) {
            PushSendResult.Delivered -> AlertEndpointAnswer.ACCEPTED
            PushSendResult.TokenUnregistered, PushSendResult.AuthFailed, is PushSendResult.Rejected ->
                AlertEndpointAnswer.REFUSED

            PushSendResult.QuotaExceeded, is PushSendResult.TransientFailure -> AlertEndpointAnswer.UNKNOWN
        }
}
