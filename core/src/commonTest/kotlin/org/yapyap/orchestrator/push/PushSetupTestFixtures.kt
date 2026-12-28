package org.yapyap.orchestrator.push

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.protocol.envelopes.PushTarget

internal val LOCAL_ACCOUNT = AccountId("local-account")
internal val LOCAL_DEVICE = PeerId("local-device")
internal val GATEWAY_ACCOUNT = AccountId("gateway-account")
internal val GATEWAY_DEVICE = PeerId("gateway-device")
internal val OTHER_GATEWAY_DEVICE = PeerId("other-gateway-device")

internal const val PROJECT_ID = "network-push"
internal val FCM_CONFIG = FcmClientConfig(PROJECT_ID, "1:42:android:abc", "AIza-public", "42")

/** A service-account key file the fake key formats accept, for [PROJECT_ID] unless another is given. */
internal fun serviceAccount(project: String = PROJECT_ID, key: String = "key-1"): String =
    """{"type":"service_account","project_id":"$project","private_key":"$key"}"""

/** Judges keys without the real parsers or Google: a service account is the JSON [serviceAccount] writes. */
internal class FakePushGatewayKeys : PushGatewayKeys {
    /** What Google answers about a key for a project. */
    var access: (project: String) -> FcmAccess = { FcmAccess.GRANTED }

    /** The projects Google was asked about, in order. */
    val asked = mutableListOf<String>()

    override suspend fun checkFcmAccess(serviceAccountJson: String, projectId: String): FcmAccess {
        if (!serviceAccountJson.startsWith("""{"type":"service_account"""")) return FcmAccess.UNUSABLE_KEY
        asked += projectId
        return access(projectId)
    }
}

/** Endpoints that answer each trial with [answer] and record the targets tried. */
internal class FakeAlertEndpoints(var answer: AlertEndpointAnswer = AlertEndpointAnswer.ACCEPTED) : AlertEndpoints {
    val tried = mutableListOf<PushTarget.Alert>()

    override suspend fun tryOut(target: PushTarget.Alert): AlertEndpointAnswer {
        tried += target
        return answer
    }
}
