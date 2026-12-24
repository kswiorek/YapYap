package org.yapyap.transport.push

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.parseQueryString
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** FCM HTTP v1 against a fake Google: the OAuth2 exchange, the token cache, the wake message and the error map. */
class FcmClientTest {

    private val target = PushTarget.Fcm(TEST_PROJECT_ID, "fcm-registration-token-of-the-phone")

    /** Google's token endpoint and FCM. Each answers from its queue, then with a fresh token or a sent message. */
    private class FakeGoogle {
        val tokenRequests = mutableListOf<HttpRequestData>()
        val sendRequests = mutableListOf<HttpRequestData>()
        val tokenAnswers = ArrayDeque<Pair<HttpStatusCode, String>>()
        val sendAnswers = ArrayDeque<Pair<HttpStatusCode, String>>()
        var sendFailure: Exception? = null

        val engine = MockEngine { request ->
            val json = headersOf(HttpHeaders.ContentType, "application/json")
            when (request.url.host) {
                "oauth2.googleapis.com" -> {
                    tokenRequests += request
                    val (status, body) = tokenAnswers.removeFirstOrNull()
                        ?: (HttpStatusCode.OK to """{"access_token":"token-${tokenRequests.size}","expires_in":3599}""")
                    respond(body, status, json)
                }
                "fcm.googleapis.com" -> {
                    sendRequests += request
                    sendFailure?.let { throw it }
                    val (status, body) = sendAnswers.removeFirstOrNull()
                        ?: (HttpStatusCode.OK to """{"name":"projects/yapyap-push/messages/0:1"}""")
                    respond(body, status, json)
                }
                else -> error("unexpected host ${request.url.host}")
            }
        }
    }

    private val google = FakeGoogle()
    private val clock = FakeClock(epochSeconds(1_766_000_000))
    private val client = DefaultFcmClient(HttpClient(google.engine), clock)

    private suspend fun sendWake(
        account: FcmServiceAccount? = null,
    ): PushSendResult = client.sendWake(account ?: testServiceAccount(), target, 1.hours)

    private fun fcmError(code: Int, status: String, errorCode: String? = null, message: String = "refused"): String {
        val details = if (errorCode == null) "" else
            ""","details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"$errorCode"}]"""
        return """{"error":{"code":$code,"message":"$message","status":"$status"$details}}"""
    }

    private fun bodyJson(request: HttpRequestData): JsonObject =
        Json.parseToJsonElement(requestBody(request).decodeToString()).jsonObject

    // --- Signing in

    @Test
    fun sendWake_firstWake_exchangesASignedAssertionForAToken() = runTest {
        assertEquals(PushSendResult.Delivered, sendWake())

        val form = parseQueryString(requestBody(google.tokenRequests.single()).decodeToString())
        assertEquals("urn:ietf:params:oauth:grant-type:jwt-bearer", form["grant_type"])
        val jwt = decodeJwt(form["assertion"]!!)
        assertEquals("RS256", jwt.header["alg"]!!.jsonPrimitive.content)
        assertEquals(TEST_CLIENT_EMAIL, jwt.claims["iss"]!!.jsonPrimitive.content)
        assertEquals("https://www.googleapis.com/auth/firebase.messaging", jwt.claims["scope"]!!.jsonPrimitive.content)
        assertEquals(TEST_TOKEN_URI, jwt.claims["aud"]!!.jsonPrimitive.content)
        assertEquals(clock.now.epochSeconds, jwt.claims["iat"]!!.jsonPrimitive.long)
        assertEquals(clock.now.epochSeconds + 3600, jwt.claims["exp"]!!.jsonPrimitive.long)
        assertTrue(testRsaKeyPair().publicKey.signatureVerifier().tryVerifySignature(jwt.signingInput, jwt.signature))
        assertEquals("Bearer token-1", google.sendRequests.single().headers[HttpHeaders.Authorization])
    }

    @Test
    fun sendWake_secondWake_reusesTheToken() = runTest {
        val account = testServiceAccount()

        sendWake(account)
        clock.advanceBy(3598.seconds)
        sendWake(account)

        assertEquals(1, google.tokenRequests.size)
        assertEquals("Bearer token-1", google.sendRequests[1].headers[HttpHeaders.Authorization])
    }

    @Test
    fun sendWake_sameKeyParsedAgain_reusesTheToken() = runTest {
        sendWake(testServiceAccount())
        sendWake(testServiceAccount())

        assertEquals(1, google.tokenRequests.size)
    }

    @Test
    fun sendWake_tokenExpired_mintsANewOne() = runTest {
        val account = testServiceAccount()

        sendWake(account)
        clock.advanceBy(3599.seconds)
        sendWake(account)

        assertEquals(2, google.tokenRequests.size)
        assertEquals("Bearer token-2", google.sendRequests[1].headers[HttpHeaders.Authorization])
    }

    @Test
    fun sendWake_anotherAccount_mintsItsOwnToken() = runTest {
        sendWake(testServiceAccount())
        sendWake(FcmServiceAccount.parse(serviceAccountJson("client_email" to "other@push")))

        assertEquals(2, google.tokenRequests.size)
    }

    @Test
    fun sendWake_fcmRefusesTheToken_mintsAFreshOneAndRetriesOnce() = runTest {
        google.sendAnswers += HttpStatusCode.Unauthorized to fcmError(401, "UNAUTHENTICATED")

        assertEquals(PushSendResult.Delivered, sendWake())

        assertEquals(2, google.tokenRequests.size)
        assertEquals(
            listOf("Bearer token-1", "Bearer token-2"),
            google.sendRequests.map { it.headers[HttpHeaders.Authorization] },
        )
    }

    @Test
    fun sendWake_fcmRefusesTheFreshTokenToo_returnsAuthFailed() = runTest {
        repeat(2) { google.sendAnswers += HttpStatusCode.Unauthorized to fcmError(401, "UNAUTHENTICATED") }

        assertEquals(PushSendResult.AuthFailed, sendWake())

        assertEquals(2, google.sendRequests.size)
    }

    @Test
    fun sendWake_bothTokensRefused_nextWakeMintsAgain() = runTest {
        val account = testServiceAccount()
        repeat(2) { google.sendAnswers += HttpStatusCode.Unauthorized to fcmError(401, "UNAUTHENTICATED") }
        sendWake(account)

        assertEquals(PushSendResult.Delivered, sendWake(account))

        assertEquals(3, google.tokenRequests.size)
        assertEquals("Bearer token-3", google.sendRequests.last().headers[HttpHeaders.Authorization])
    }

    @Test
    fun sendWake_assertionRefused_returnsAuthFailedWithoutSending() = runTest {
        google.tokenAnswers += HttpStatusCode.BadRequest to
                """{"error":"invalid_grant","error_description":"Invalid JWT Signature."}"""

        assertEquals(PushSendResult.AuthFailed, sendWake())

        assertTrue(google.sendRequests.isEmpty())
    }

    @Test
    fun sendWake_tokenEndpointRateLimits_returnsQuotaExceeded() = runTest {
        google.tokenAnswers += HttpStatusCode.TooManyRequests to "{}"

        assertEquals(PushSendResult.QuotaExceeded, sendWake())
    }

    @Test
    fun sendWake_tokenEndpointDown_returnsTransientFailure() = runTest {
        google.tokenAnswers += HttpStatusCode.ServiceUnavailable to "{}"

        assertEquals(PushSendResult.TransientFailure(503, null), sendWake())
    }

    @Test
    fun sendWake_tokenAnswerWithoutToken_returnsTransientFailureAndCachesNothing() = runTest {
        val account = testServiceAccount()
        google.tokenAnswers += HttpStatusCode.OK to """{"token_type":"Bearer"}"""

        assertEquals(PushSendResult.TransientFailure(200, "MALFORMED_TOKEN_RESPONSE"), sendWake(account))
        assertEquals(PushSendResult.Delivered, sendWake(account))

        assertEquals(2, google.tokenRequests.size)
    }

    // --- The wake message

    @Test
    fun sendWake_message_postsAHighPriorityDataOnlyWake() = runTest {
        sendWake()

        val request = google.sendRequests.single()
        assertEquals("/v1/projects/$TEST_PROJECT_ID/messages:send", request.url.encodedPath)
        val message = bodyJson(request)["message"]!!.jsonObject
        assertEquals(target.token, message["token"]!!.jsonPrimitive.content)
        assertEquals("HIGH", message["android"]!!.jsonObject["priority"]!!.jsonPrimitive.content)
        assertEquals("3600s", message["android"]!!.jsonObject["ttl"]!!.jsonPrimitive.content)
        assertEquals(JsonObject(mapOf("v" to JsonPrimitive("1"))), message["data"])
        assertNull(message["notification"], "a data-only message")
    }

    @Test
    fun sendWake_keyOfAnotherProject_sendsForThePhonesProject() = runTest {
        client.sendWake(testServiceAccount(), PushTarget.Fcm("alices-project", "token"), 1.hours)

        assertEquals("/v1/projects/alices-project/messages:send", google.sendRequests.single().url.encodedPath)
    }

    @Test
    fun checkAccess_asksFcmToValidateOnly_andNamesNoPhone() = runTest {
        assertEquals(PushSendResult.Delivered, client.checkAccess(testServiceAccount(), "alices-project"))

        val request = google.sendRequests.single()
        val body = bodyJson(request)
        assertEquals("/v1/projects/alices-project/messages:send", request.url.encodedPath)
        assertEquals("true", body["validate_only"]!!.jsonPrimitive.content)
        assertNull(body["message"]!!.jsonObject["token"])
    }

    @Test
    fun checkAccess_roleMissing_returnsAuthFailed() = runTest {
        google.sendAnswers += HttpStatusCode.Forbidden to fcmError(403, "PERMISSION_DENIED")

        assertEquals(PushSendResult.AuthFailed, client.checkAccess(testServiceAccount(), "alices-project"))
    }

    @Test
    fun sendWake_ttlOutsideFcmRange_refused() = runTest {
        val account = testServiceAccount()

        assertFailsWith<IllegalArgumentException> {
            client.sendWake(account, target, (-1).seconds)
        }
        assertFailsWith<IllegalArgumentException> {
            client.sendWake(account, target, 29.days)
        }
    }

    // --- FCM's answers

    @Test
    fun sendWake_unregistered_returnsTokenUnregistered() = runTest {
        google.sendAnswers += HttpStatusCode.NotFound to fcmError(404, "NOT_FOUND", "UNREGISTERED")

        assertEquals(PushSendResult.TokenUnregistered, sendWake())
    }

    @Test
    fun sendWake_senderIdMismatch_returnsTokenUnregistered() = runTest {
        google.sendAnswers += HttpStatusCode.Forbidden to fcmError(403, "PERMISSION_DENIED", "SENDER_ID_MISMATCH")

        assertEquals(PushSendResult.TokenUnregistered, sendWake())
    }

    @Test
    fun sendWake_permissionDenied_returnsAuthFailed() = runTest {
        google.sendAnswers += HttpStatusCode.Forbidden to fcmError(403, "PERMISSION_DENIED")

        assertEquals(PushSendResult.AuthFailed, sendWake())
    }

    @Test
    fun sendWake_quotaExceeded_returnsQuotaExceeded() = runTest {
        google.sendAnswers += HttpStatusCode.TooManyRequests to fcmError(429, "RESOURCE_EXHAUSTED", "QUOTA_EXCEEDED")

        assertEquals(PushSendResult.QuotaExceeded, sendWake())
    }

    @Test
    fun sendWake_invalidArgument_returnsRejectedWithTheCodeOnly() = runTest {
        google.sendAnswers += HttpStatusCode.BadRequest to
                fcmError(400, "INVALID_ARGUMENT", "INVALID_ARGUMENT", message = "token ${target.token} is invalid")

        val result = sendWake()

        assertEquals(PushSendResult.Rejected(400, "INVALID_ARGUMENT"), result)
    }

    @Test
    fun sendWake_unavailable_returnsTransientFailure() = runTest {
        google.sendAnswers += HttpStatusCode.ServiceUnavailable to fcmError(503, "UNAVAILABLE", "UNAVAILABLE")

        assertEquals(PushSendResult.TransientFailure(503, "UNAVAILABLE"), sendWake())
    }

    @Test
    fun sendWake_answerNotJson_returnsResultWithoutDetail() = runTest {
        google.sendAnswers += HttpStatusCode.BadGateway to "<html>Bad Gateway</html>"

        assertEquals(PushSendResult.TransientFailure(502, null), sendWake())
    }

    @Test
    fun sendWake_networkFailure_returnsTransientFailureWithoutTheMessage() = runTest {
        google.sendFailure = FakeNetworkException("connect to https://fcm.googleapis.com failed for ${target.token}")

        val result = sendWake()

        assertEquals(PushSendResult.TransientFailure(null, "FakeNetworkException"), result)
        assertFalse(result.toString().contains(target.token))
    }
}
