package org.yapyap.transport.push

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.HttpStatusCode.Companion.Gone
import io.ktor.http.HttpStatusCode.Companion.NotFound
import io.ktor.http.content.*
import kotlinx.coroutines.CancellationException
import org.yapyap.protocol.envelopes.PushTarget
import kotlin.time.Duration

/**
 * [WebPushClient] with [http], a [webPushHttpClient] the composition root owns and closes. Each wake is the [PushWakeMarker] JSON,
 * encrypted by [encryption] and posted with `Urgency: high`: push carries only user-visible wakes.
 */
internal class DefaultWebPushClient(
    private val http: HttpClient,
    private val encryption: WebPushEncryption = WebPushEncryption(),
) : WebPushClient {

    override suspend fun sendWake(
        target: PushTarget.UnifiedPush,
        ttl: Duration,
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
            plaintext = PushWakeMarker.json.toString().encodeToByteArray(),
            receiverPublicKey = target.p256dhPublicKey,
            authSecret = target.authSecret,
        )
        val exchange = pushHttpExchange {
            http.post(endpoint) {
                header(HttpHeaders.ContentEncoding, CONTENT_ENCODING)
                header(TTL_HEADER, ttl.inWholeSeconds.toString())
                header(URGENCY_HEADER, URGENCY_HIGH)
                setBody(ByteArrayContent(body, ContentType.Application.OctetStream))
            }
        }
        return when (exchange) {
            is PushHttpExchange.Failed -> exchange.result
            is PushHttpExchange.Answered -> result(exchange.status)
        }
    }

    private fun result(status: Int): PushSendResult =
        pushSendResultFor(status, tokenUnregisteredStatuses = setOf(NotFound.value, Gone.value))

    companion object {
        private const val CONTENT_ENCODING = "aes128gcm"
        private const val TTL_HEADER = "TTL"
        private const val URGENCY_HEADER = "Urgency"
        private const val URGENCY_HIGH = "high"
    }
}
