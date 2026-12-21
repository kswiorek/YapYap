package org.yapyap.transport.push

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.DEFAULT_PORT
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode.Companion.Forbidden
import io.ktor.http.HttpStatusCode.Companion.Gone
import io.ktor.http.HttpStatusCode.Companion.NotFound
import io.ktor.http.HttpStatusCode.Companion.TooManyRequests
import io.ktor.http.HttpStatusCode.Companion.Unauthorized
import io.ktor.http.Url
import io.ktor.http.content.ByteArrayContent
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.PushWakeUrgency
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * [WebPushClient] with [http], which the composition root owns and closes. Each wake is the [PushWakeMarker] JSON,
 * encrypted by [encryption] and posted with `Urgency: high`: push carries only user-visible wakes.
 */
internal class DefaultWebPushClient(
    private val http: HttpClient,
    private val clock: Clock = Clock.System,
    private val encryption: WebPushEncryption = WebPushEncryption(),
) : WebPushClient {

    override suspend fun sendWake(
        target: PushTarget.UnifiedPush,
        urgency: PushWakeUrgency,
        ttl: Duration,
        vapid: VapidKeyPair?,
    ): PushSendResult {
        require(ttl >= Duration.ZERO) { "WebPush ttl must not be negative" }
        val endpoint = try {
            Url(target.endpointUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return PushSendResult.TokenUnregistered
        }
        val body = encryption.encrypt(
            plaintext = PushWakeMarker.json(urgency).toString().encodeToByteArray(),
            receiverPublicKey = target.p256dhPublicKey,
            authSecret = target.authSecret,
        )
        val authorization = vapid?.let { authorization(it, origin(endpoint)) }
        val exchange = pushHttpExchange {
            http.post(endpoint) {
                header(HttpHeaders.ContentEncoding, CONTENT_ENCODING)
                header(TTL_HEADER, ttl.inWholeSeconds.toString())
                header(URGENCY_HEADER, URGENCY_HIGH)
                if (authorization != null) header(HttpHeaders.Authorization, authorization)
                setBody(ByteArrayContent(body, ContentType.Application.OctetStream))
            }
        }
        return when (exchange) {
            is PushHttpExchange.Failed -> exchange.result
            is PushHttpExchange.Answered -> result(exchange.status)
        }
    }

    /** RFC 8292 §3: `vapid t=<ES256 JWT>, k=<the public key>`. */
    private suspend fun authorization(vapid: VapidKeyPair, audience: String): String {
        val claims = buildJsonObject {
            put("aud", audience)
            put("exp", (clock.now() + VAPID_TOKEN_LIFETIME).epochSeconds)
            put("sub", VAPID_SUBJECT)
        }
        val signingInput = PushJwt.signingInput(ES256_HEADER, claims)
        val token = PushJwt.token(signingInput, vapid.sign(signingInput.encodeToByteArray()))
        return "vapid t=$token, k=${PushJwt.base64Url.encode(vapid.publicKey)}"
    }

    private fun result(status: Int): PushSendResult = when (status) {
        in 200..299 -> PushSendResult.Delivered
        NotFound.value, Gone.value -> PushSendResult.TokenUnregistered
        Unauthorized.value, Forbidden.value -> PushSendResult.AuthFailed
        TooManyRequests.value -> PushSendResult.QuotaExceeded
        in 400..499 -> PushSendResult.Rejected(status, null)
        else -> PushSendResult.TransientFailure(status, null)
    }

    companion object {
        private const val CONTENT_ENCODING = "aes128gcm"
        private const val TTL_HEADER = "TTL"
        private const val URGENCY_HEADER = "Urgency"
        private const val URGENCY_HIGH = "high"

        /**
         * How long a VAPID token is valid. RFC 8292 §2 caps `exp` at 24 hours after the request; half of that
         * leaves room for a clock that runs ahead of the push service's.
         */
        private val VAPID_TOKEN_LIFETIME: Duration = 12.hours

        /**
         * The `sub` contact RFC 8292 §2.1 asks for. A gateway has no operator address to publish, and the
         * `.invalid` domain (RFC 2606) reaches no one.
         */
        private const val VAPID_SUBJECT = "mailto:push@yapyap.invalid"

        private val ES256_HEADER: JsonObject = buildJsonObject {
            put("typ", "JWT")
            put("alg", "ES256")
        }

        /** The endpoint's origin (RFC 6454), the VAPID audience: scheme and host, and the port if not the default. */
        private fun origin(url: Url): String {
            val port = url.specifiedPort.takeIf { it != DEFAULT_PORT && it != url.protocol.defaultPort }
            return "${url.protocol.name}://${url.host}" + if (port != null) ":$port" else ""
        }
    }
}
