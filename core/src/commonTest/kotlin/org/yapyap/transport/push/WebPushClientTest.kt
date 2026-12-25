package org.yapyap.transport.push

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.envelopes.PushTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** WebPush to a UnifiedPush endpoint: the encrypted wake, its headers and the status map. */
class WebPushClientTest {

    private val endpoint = "https://updates.push.services.mozilla.com/wpush/v2/gAAAAABexample"
    private val requests = mutableListOf<HttpRequestData>()
    private var answer: HttpStatusCode = HttpStatusCode.Created
    private var failure: Exception? = null
    private val engine = MockEngine { request ->
        requests += request
        failure?.let { throw it }
        respond("", answer)
    }
    private val client = DefaultWebPushClient(HttpClient(engine))

    private fun target(receiver: WebPushReceiver, url: String = endpoint) =
        PushTarget.UnifiedPush(url, receiver.publicKey, receiver.authSecret)

    private suspend fun sendWake(
        receiver: WebPushReceiver? = null,
        url: String = endpoint,
    ): PushSendResult =
        client.sendWake(target(receiver ?: WebPushReceiver.generate(), url), 1.hours)

    private suspend fun resultFor(status: HttpStatusCode): PushSendResult {
        answer = status
        return sendWake()
    }

    @Test
    fun sendWake_postsTheEncryptedWake() = runTest {
        val receiver = WebPushReceiver.generate()

        assertEquals(PushSendResult.Delivered, sendWake(receiver))

        val request = requests.single()
        assertEquals(endpoint, request.url.toString())
        assertEquals("aes128gcm", request.headers[HttpHeaders.ContentEncoding])
        assertEquals("3600", request.headers["TTL"])
        assertEquals("high", request.headers["Urgency"])
        assertNull(request.headers[HttpHeaders.Authorization])
        assertEquals(ContentType.Application.OctetStream, request.body.contentType)
        assertEquals("""{"v":"1"}""", receiver.decrypt(requestBody(request)).decodeToString())
    }

    @Test
    fun sendAlert_postsToTheEndpointWithoutABody() = runTest {
        val alert = "https://push.example/KEY?title=YapYap&body=New"

        assertEquals(PushSendResult.Delivered, client.sendAlert(PushTarget.Alert(alert)))

        val request = requests.single()
        assertEquals(HttpMethod.Post, request.method)
        assertEquals(alert, request.url.toString())
        assertIs<OutgoingContent.NoContent>(request.body)
        assertNull(request.headers[HttpHeaders.ContentEncoding])
    }

    @Test
    fun sendWake_accepted_returnsDelivered() = runTest {
        // Autopush answers 201, ntfy 200.
        assertEquals(PushSendResult.Delivered, resultFor(HttpStatusCode.Created))
        assertEquals(PushSendResult.Delivered, resultFor(HttpStatusCode.OK))
        assertEquals(PushSendResult.Delivered, resultFor(HttpStatusCode.Accepted))
    }

    @Test
    fun sendWake_subscriptionGone_returnsTokenUnregistered() = runTest {
        assertEquals(PushSendResult.TokenUnregistered, resultFor(HttpStatusCode.NotFound))
        assertEquals(PushSendResult.TokenUnregistered, resultFor(HttpStatusCode.Gone))
    }

    @Test
    fun sendWake_endpointWantsASenderKey_returnsAuthFailed() = runTest {
        assertEquals(PushSendResult.AuthFailed, resultFor(HttpStatusCode.Unauthorized))
        assertEquals(PushSendResult.AuthFailed, resultFor(HttpStatusCode.Forbidden))
    }

    @Test
    fun sendWake_rateLimited_returnsQuotaExceeded() = runTest {
        assertEquals(PushSendResult.QuotaExceeded, resultFor(HttpStatusCode.TooManyRequests))
    }

    @Test
    fun sendWake_otherClientError_returnsRejected() = runTest {
        assertEquals(PushSendResult.Rejected(413, null), resultFor(HttpStatusCode.PayloadTooLarge))
        assertEquals(PushSendResult.Rejected(400, null), resultFor(HttpStatusCode.BadRequest))
    }

    @Test
    fun sendWake_serverError_returnsTransientFailure() = runTest {
        assertEquals(PushSendResult.TransientFailure(502, null), resultFor(HttpStatusCode.BadGateway))
    }

    @Test
    fun sendWake_endpointNotOnThePublicInternet_returnsTokenUnregistered() = runTest {
        failure = NonPublicAddressException()

        assertEquals(PushSendResult.TokenUnregistered, sendWake())
    }

    @Test
    fun sendWake_keyNotOnTheCurve_returnsTokenUnregistered_andSendsNothing() = runTest {
        val target = PushTarget.UnifiedPush(endpoint, ByteArray(65) { if (it == 0) 4 else 1 }, ByteArray(16))

        assertEquals(PushSendResult.TokenUnregistered, client.sendWake(target, 1.hours))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun sendWake_networkFailure_returnsTransientFailureWithoutTheEndpoint() = runTest {
        failure = FakeNetworkException("connect timed out [url=$endpoint]")

        val result = sendWake()

        assertEquals(PushSendResult.TransientFailure(null, "FakeNetworkException"), result)
        assertFalse(result.toString().contains("gAAAAABexample"))
    }
}
