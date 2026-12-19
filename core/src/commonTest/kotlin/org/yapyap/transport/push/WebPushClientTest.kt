package org.yapyap.transport.push

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDSA
import dev.whyoleg.cryptography.algorithms.SHA256
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.PushWakeUrgency
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** WebPush to a UnifiedPush endpoint: the encrypted wake, its headers, VAPID and the status map. */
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
    private val clock = FakeClock(epochSeconds(1_766_000_000))
    private val client = DefaultWebPushClient(HttpClient(engine), clock)

    private fun target(receiver: WebPushReceiver, url: String = endpoint) =
        PushTarget.UnifiedPush(url, receiver.publicKey, receiver.authSecret)

    private suspend fun sendWake(
        receiver: WebPushReceiver? = null,
        url: String = endpoint,
        vapid: VapidKeyPair? = null,
    ): PushSendResult =
        client.sendWake(target(receiver ?: WebPushReceiver.generate(), url), PushWakeUrgency.MESSAGE, 1.hours, vapid)

    private suspend fun resultFor(status: HttpStatusCode): PushSendResult {
        answer = status
        return sendWake()
    }

    /** The VAPID header's token and key: `vapid t=<jwt>, k=<key>`. */
    private fun vapidHeader(request: HttpRequestData): Pair<DecodedJwt, ByteArray> {
        val value = request.headers[HttpHeaders.Authorization]!!
        val match = Regex("""^vapid t=([^,]+), k=(\S+)$""").find(value)!!
        return decodeJwt(match.groupValues[1]) to PushJwt.base64Url.decode(match.groupValues[2])
    }

    @Test
    fun sendWake_withoutVapid_postsTheEncryptedWake() = runTest {
        val receiver = WebPushReceiver.generate()

        assertEquals(PushSendResult.Delivered, sendWake(receiver))

        val request = requests.single()
        assertEquals(endpoint, request.url.toString())
        assertEquals("aes128gcm", request.headers[HttpHeaders.ContentEncoding])
        assertEquals("3600", request.headers["TTL"])
        assertEquals("high", request.headers["Urgency"])
        assertNull(request.headers[HttpHeaders.Authorization])
        assertEquals(ContentType.Application.OctetStream, request.body.contentType)
        assertEquals("""{"v":"1","u":"m"}""", receiver.decrypt(requestBody(request)).decodeToString())
    }

    @Test
    fun sendWake_call_encryptsTheCallMarkerWithItsTtl() = runTest {
        val receiver = WebPushReceiver.generate()

        client.sendWake(target(receiver), PushWakeUrgency.CALL, 60.seconds, vapid = null)

        val request = requests.single()
        assertEquals("60", request.headers["TTL"])
        assertEquals("""{"v":"1","u":"c"}""", receiver.decrypt(requestBody(request)).decodeToString())
    }

    @Test
    fun sendWake_withVapid_signsATokenForTheEndpointOrigin() = runTest {
        val vapid = VapidKeyPair.generate()

        sendWake(vapid = vapid)

        val (jwt, key) = vapidHeader(requests.single())
        assertTrue(key.contentEquals(vapid.publicKey))
        assertEquals("ES256", jwt.header["alg"]!!.jsonPrimitive.content)
        assertEquals("https://updates.push.services.mozilla.com", jwt.claims["aud"]!!.jsonPrimitive.content)
        assertEquals(clock.now.epochSeconds + 12 * 3600, jwt.claims["exp"]!!.jsonPrimitive.long)
        assertEquals("mailto:push@yapyap.invalid", jwt.claims["sub"]!!.jsonPrimitive.content)
        val verifier = CryptographyProvider.Default.get(ECDSA).publicKeyDecoder(EC.Curve.P256)
            .decodeFromByteArray(EC.PublicKey.Format.RAW, key)
            .signatureVerifier(SHA256, ECDSA.SignatureFormat.RAW)
        assertTrue(verifier.tryVerifySignature(jwt.signingInput, jwt.signature))
    }

    @Test
    fun sendWake_vapidAudience_keepsAPortOnlyWhenNotTheDefault() = runTest {
        val vapid = VapidKeyPair.generate()

        sendWake(url = "https://push.example.org:8443/up/abc?up=1", vapid = vapid)
        sendWake(url = "https://push.example.org:443/up/abc", vapid = vapid)

        assertEquals(
            listOf("https://push.example.org:8443", "https://push.example.org"),
            requests.map { vapidHeader(it).first.claims["aud"]!!.jsonPrimitive.content },
        )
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
    fun sendWake_vapidMissingOrRefused_returnsAuthFailed() = runTest {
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
    fun sendWake_networkFailure_returnsTransientFailureWithoutTheEndpoint() = runTest {
        failure = FakeNetworkException("connect timed out [url=$endpoint]")

        val result = sendWake()

        assertEquals(PushSendResult.TransientFailure(null, "FakeNetworkException"), result)
        assertFalse(result.toString().contains("gAAAAABexample"))
    }
}
