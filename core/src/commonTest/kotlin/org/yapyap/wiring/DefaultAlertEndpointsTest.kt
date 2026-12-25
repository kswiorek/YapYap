package org.yapyap.wiring

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.push.AlertEndpointAnswer
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.testfixtures.RecordingWebPushClient
import org.yapyap.transport.push.PushSendResult
import kotlin.test.Test
import kotlin.test.assertEquals

class DefaultAlertEndpointsTest {

    private val webPush = RecordingWebPushClient()
    private val endpoints = DefaultAlertEndpoints(webPush)

    @Test
    fun tryOut_pushesToTheTarget_andReadsTheAnswer() = runTest {
        val target = PushTarget.Alert("https://push.example/KEY")
        val expected = mapOf(
            PushSendResult.Delivered to AlertEndpointAnswer.ACCEPTED,
            PushSendResult.TokenUnregistered to AlertEndpointAnswer.REFUSED,
            PushSendResult.AuthFailed to AlertEndpointAnswer.REFUSED,
            PushSendResult.Rejected(400, null) to AlertEndpointAnswer.REFUSED,
            PushSendResult.QuotaExceeded to AlertEndpointAnswer.UNKNOWN,
            PushSendResult.TransientFailure(500, null) to AlertEndpointAnswer.UNKNOWN,
        )
        for ((result, answer) in expected) {
            webPush.alertAnswer = result
            assertEquals(answer, endpoints.tryOut(target), "$result")
        }
        assertEquals(expected.size, webPush.alerts.count { it == target })
    }
}
