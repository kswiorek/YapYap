package org.yapyap.wiring

import org.yapyap.orchestrator.push.FcmAccess
import org.yapyap.orchestrator.push.PushGatewayKeys
import org.yapyap.transport.push.FcmClient
import org.yapyap.transport.push.FcmServiceAccount
import org.yapyap.transport.push.PushSendResult

/** The service-account key as the FCM sender parses it, and Google's answer about it through [fcm]. */
internal class DefaultPushGatewayKeys(private val fcm: FcmClient) : PushGatewayKeys {
    override suspend fun checkFcmAccess(serviceAccountJson: String, projectId: String): FcmAccess {
        val account = try {
            FcmServiceAccount.parse(serviceAccountJson)
        } catch (_: IllegalArgumentException) {
            return FcmAccess.UNUSABLE_KEY
        }
        return when (fcm.checkAccess(account, projectId)) {
            PushSendResult.Delivered -> FcmAccess.GRANTED
            // The last two are about the message, which is fixed: FCM knows no such project, or won't have it send.
            PushSendResult.AuthFailed, PushSendResult.TokenUnregistered, is PushSendResult.Rejected -> FcmAccess.DENIED
            PushSendResult.QuotaExceeded, is PushSendResult.TransientFailure -> FcmAccess.UNKNOWN
        }
    }
}
