package org.yapyap.wiring

import org.yapyap.orchestrator.push.AlertEndpointAnswer
import org.yapyap.orchestrator.push.AlertEndpoints
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.transport.push.PushSendResult
import org.yapyap.transport.push.WebPushClient
import org.yapyap.transport.push.WebPushEncryption
import kotlin.time.Duration

/**
 * Tries endpoints out through [webPush], the sender the forwarding devices use. Its HTTP client may be one that also
 * reaches private addresses, since the endpoint is this device's own.
 */
internal class DefaultAlertEndpoints(
    private val webPush: WebPushClient,
    private val encryption: WebPushEncryption = WebPushEncryption(),
) : AlertEndpoints {
    override suspend fun targetFor(endpointUrl: String): PushTarget.UnifiedPush {
        val keys = encryption.newReceiverKeys()
        return PushTarget.UnifiedPush(endpointUrl, keys.publicKey, keys.authSecret)
    }

    override suspend fun tryOut(target: PushTarget.UnifiedPush): AlertEndpointAnswer =
        when (webPush.sendWake(target, ttl = Duration.ZERO)) {
            PushSendResult.Delivered -> AlertEndpointAnswer.ACCEPTED
            PushSendResult.TokenUnregistered, PushSendResult.AuthFailed, is PushSendResult.Rejected ->
                AlertEndpointAnswer.REFUSED

            PushSendResult.QuotaExceeded, is PushSendResult.TransientFailure -> AlertEndpointAnswer.UNKNOWN
        }
}
