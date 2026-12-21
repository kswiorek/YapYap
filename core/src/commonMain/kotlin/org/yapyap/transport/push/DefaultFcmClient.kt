package org.yapyap.transport.push

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode.Companion.Forbidden
import io.ktor.http.HttpStatusCode.Companion.NotFound
import io.ktor.http.HttpStatusCode.Companion.TooManyRequests
import io.ktor.http.HttpStatusCode.Companion.Unauthorized
import io.ktor.http.Parameters
import io.ktor.http.content.TextContent
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.PushWakeUrgency
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * [FcmClient] over FCM HTTP v1 with [http], which the composition root owns and closes.
 *
 * Signing in: an RS256 assertion signed by the service account is exchanged at its `token_uri` for an OAuth2
 * access token, kept in memory for the account in use until it expires. A token FCM refuses (401) is dropped, and
 * the wake gets one freshly minted token and one more try, since a token can expire in flight or be revoked.
 *
 * The token's lifetime is measured from just before its exchange, so it is never kept past Google's own expiry, and
 * there is no refresh margin to choose: a token that expires in flight is the 401 retry's case.
 */
internal class DefaultFcmClient(
    private val http: HttpClient,
    private val clock: Clock = Clock.System,
) : FcmClient {

    private class AccessToken(val account: FcmServiceAccount, val value: String, val expiresAt: Instant)

    private sealed interface TokenOutcome {
        class Ready(val token: AccessToken) : TokenOutcome
        class Failed(val result: PushSendResult) : TokenOutcome
    }

    private sealed interface Attempt {
        class Done(val result: PushSendResult) : Attempt
        class Unauthorized(val token: AccessToken) : Attempt
    }

    private val tokenLock = Mutex()

    /** The last token minted, for its account only; guarded by [tokenLock]. */
    private var cached: AccessToken? = null

    override suspend fun sendWake(
        account: FcmServiceAccount,
        target: PushTarget.Fcm,
        urgency: PushWakeUrgency,
        ttl: Duration,
    ): PushSendResult {
        require(ttl >= Duration.ZERO && ttl <= FCM_MAX_TTL) { "FCM ttl must be within 0..$FCM_MAX_TTL" }
        val message = message(target, urgency, ttl).toString()
        val refused = when (val first = attempt(account, message)) {
            is Attempt.Done -> return first.result
            is Attempt.Unauthorized -> first.token
        }
        forget(refused)
        return when (val second = attempt(account, message)) {
            is Attempt.Done -> second.result
            is Attempt.Unauthorized -> {
                forget(second.token)
                PushSendResult.AuthFailed
            }
        }
    }

    private suspend fun attempt(account: FcmServiceAccount, message: String): Attempt {
        val token = when (val outcome = accessToken(account)) {
            is TokenOutcome.Ready -> outcome.token
            is TokenOutcome.Failed -> return Attempt.Done(outcome.result)
        }
        val exchange = pushHttpExchange {
            http.post(sendUrl(account.projectId)) {
                header(HttpHeaders.Authorization, "Bearer ${token.value}")
                setBody(TextContent(message, ContentType.Application.Json))
            }
        }
        return when (exchange) {
            is PushHttpExchange.Failed -> Attempt.Done(exchange.result)
            is PushHttpExchange.Answered -> when (exchange.status) {
                Unauthorized.value -> Attempt.Unauthorized(token)
                else -> Attempt.Done(sendResult(exchange))
            }
        }
    }

    /** A usable token for [account]: the cached one unless it has expired or is another account's. */
    private suspend fun accessToken(account: FcmServiceAccount): TokenOutcome = tokenLock.withLock {
        val current = cached
        if (current != null && current.account === account && clock.now() < current.expiresAt) {
            return@withLock TokenOutcome.Ready(current)
        }
        mint(account).also { if (it is TokenOutcome.Ready) cached = it.token }
    }

    /** Drops [token], which FCM refused. A token minted since then by another send stays. */
    private suspend fun forget(token: AccessToken) {
        tokenLock.withLock { if (cached === token) cached = null }
    }

    private suspend fun mint(account: FcmServiceAccount): TokenOutcome {
        val issuedAt = clock.now()
        val claims = buildJsonObject {
            put("iss", account.clientEmail)
            put("scope", FCM_SCOPE)
            put("aud", account.tokenUri)
            put("iat", issuedAt.epochSeconds)
            put("exp", (issuedAt + ASSERTION_LIFETIME).epochSeconds)
        }
        val signingInput = PushJwt.signingInput(RS256_HEADER, claims)
        val assertion = PushJwt.token(signingInput, account.sign(signingInput.encodeToByteArray()))
        val form = Parameters.build {
            append("grant_type", JWT_BEARER_GRANT)
            append("assertion", assertion)
        }
        val exchange = pushHttpExchange { http.post(account.tokenUri) { setBody(FormDataContent(form)) } }
        val answer = when (exchange) {
            is PushHttpExchange.Failed -> return TokenOutcome.Failed(exchange.result)
            is PushHttpExchange.Answered -> exchange
        }
        return when (answer.status) {
            in 200..299 -> parseAccessToken(account, answer.body, issuedAt)?.let { TokenOutcome.Ready(it) }
                ?: TokenOutcome.Failed(PushSendResult.TransientFailure(answer.status, MALFORMED_TOKEN_RESPONSE))
            TooManyRequests.value -> TokenOutcome.Failed(PushSendResult.QuotaExceeded)
            in 400..499 -> TokenOutcome.Failed(PushSendResult.AuthFailed)
            else -> TokenOutcome.Failed(PushSendResult.TransientFailure(answer.status, null))
        }
    }

    /** The token in Google's answer [body], or null when it is not one. */
    private fun parseAccessToken(account: FcmServiceAccount, body: String, issuedAt: Instant): AccessToken? {
        val root = parseJsonObject(body) ?: return null
        val value = (root["access_token"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val expiresIn = (root["expires_in"] as? JsonPrimitive)?.longOrNull
        if (value.isNullOrBlank() || expiresIn == null || expiresIn <= 0) return null
        return AccessToken(account, value, issuedAt + expiresIn.seconds)
    }

    private fun message(target: PushTarget.Fcm, urgency: PushWakeUrgency, ttl: Duration): JsonObject =
        buildJsonObject {
            putJsonObject("message") {
                put("token", target.token)
                putJsonObject("android") {
                    put("priority", "HIGH")
                    put("ttl", "${ttl.inWholeSeconds}s")
                }
                put("data", PushWakeMarker.json(urgency))
            }
        }

    private fun sendResult(answer: PushHttpExchange.Answered): PushSendResult {
        val code = errorCode(answer.body)
        return when {
            answer.status in 200..299 -> PushSendResult.Delivered
            answer.status == NotFound.value -> PushSendResult.TokenUnregistered
            answer.status == Forbidden.value && code == SENDER_ID_MISMATCH -> PushSendResult.TokenUnregistered
            answer.status == Forbidden.value -> PushSendResult.AuthFailed
            answer.status == TooManyRequests.value -> PushSendResult.QuotaExceeded
            answer.status in 400..499 -> PushSendResult.Rejected(answer.status, code)
            else -> PushSendResult.TransientFailure(answer.status, code)
        }
    }

    /**
     * FCM's error code from an error [body]: the `FcmError` detail's `errorCode` (`UNREGISTERED`), else the
     * status (`INVALID_ARGUMENT`). Only an upper-case code is taken, never free text.
     */
    private fun errorCode(body: String): String? {
        val error = parseJsonObject(body)?.get("error") as? JsonObject ?: return null
        val fcmCode = (error["details"] as? JsonArray).orEmpty()
            .filterIsInstance<JsonObject>()
            .firstOrNull { (it["@type"] as? JsonPrimitive)?.content?.endsWith(FCM_ERROR_TYPE) == true }
            ?.let { (it["errorCode"] as? JsonPrimitive)?.content }
        val status = (error["status"] as? JsonPrimitive)?.content
        return listOfNotNull(fcmCode, status).firstOrNull { ERROR_CODE.matches(it) }
    }

    companion object {
        private const val FCM_SCOPE = "https://www.googleapis.com/auth/firebase.messaging"
        private const val JWT_BEARER_GRANT = "urn:ietf:params:oauth:grant-type:jwt-bearer"
        private const val FCM_ERROR_TYPE = "google.firebase.fcm.v1.FcmError"
        private const val SENDER_ID_MISMATCH = "SENDER_ID_MISMATCH"
        private const val MALFORMED_TOKEN_RESPONSE = "MALFORMED_TOKEN_RESPONSE"
        private val ERROR_CODE = Regex("[A-Z_]+")

        /** Google's longest assertion lifetime: `exp` at most an hour after `iat`. */
        private val ASSERTION_LIFETIME: Duration = 1.hours

        private val RS256_HEADER: JsonObject = buildJsonObject {
            put("alg", "RS256")
            put("typ", "JWT")
        }

        private fun sendUrl(projectId: String): String =
            "https://fcm.googleapis.com/v1/projects/${projectId.encodeURLPathPart()}/messages:send"
    }
}
