package org.yapyap.wiring

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.push.FcmAccess
import org.yapyap.testfixtures.RecordingFcmClient
import org.yapyap.transport.push.PushSendResult
import org.yapyap.transport.push.serviceAccountJson
import kotlin.test.Test
import kotlin.test.assertEquals

class DefaultPushGatewayKeysTest {

    private val fcm = RecordingFcmClient()
    private val keys = DefaultPushGatewayKeys(fcm)

    @Test
    fun checkFcmAccess_notAUsableKeyFile_isUnusable() = runTest {
        for (key in listOf("not json", serviceAccountJson("private_key" to null))) {
            assertEquals(FcmAccess.UNUSABLE_KEY, keys.checkFcmAccess(key, "project"))
        }
    }

    @Test
    fun checkFcmAccess_readsGooglesAnswer() = runTest {
        val expected = mapOf(
            PushSendResult.Delivered to FcmAccess.GRANTED,
            PushSendResult.AuthFailed to FcmAccess.DENIED,
            PushSendResult.TokenUnregistered to FcmAccess.DENIED,
            PushSendResult.Rejected(400, null) to FcmAccess.DENIED,
            PushSendResult.QuotaExceeded to FcmAccess.UNKNOWN,
            PushSendResult.TransientFailure(null, null) to FcmAccess.UNKNOWN,
        )
        for ((answer, access) in expected) {
            fcm.access = answer
            assertEquals(access, keys.checkFcmAccess(serviceAccountJson(), "project"), "$answer")
        }
    }
}
