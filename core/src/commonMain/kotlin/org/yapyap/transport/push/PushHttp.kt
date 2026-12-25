package org.yapyap.transport.push

import io.ktor.client.HttpClient
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * The HTTP client the push senders share, on this platform's engine. The composition root builds one and closes it
 * on stop; tests give the senders one on Ktor's `MockEngine` instead.
 */
internal expect fun pushHttpClient(): HttpClient

/**
 * [pushHttpClient] for WebPush endpoints, which are URLs that members supply: it connects to public addresses only
 * ([isPublicAddress]), checked on the address it really connects to, and follows no redirect. A request to any other
 * address fails with [NonPublicAddressException].
 */
internal expect fun webPushHttpClient(): HttpClient

/**
 * [pushHttpClient] for trying out an endpoint of this device's own: it refuses what a forwarding device's
 * [webPushHttpClient] would, so an endpoint that passes here is one the others reach too.
 */
internal expect fun ownEndpointHttpClient(): HttpClient

/** The host has no address on the public internet ([isPublicAddress]), so nothing was connected to. */
internal class NonPublicAddressException : IOException("the host has no public address")

/**
 * Runs [request] and reads its answer, at most [maxBodyBytes] of the body: a member's endpoint could send without
 * end. A host that is not on the public internet is [PushSendResult.TokenUnregistered], as this device can never push
 * there. Any other failure to get an answer (but cancellation) is a
 * [PushSendResult.TransientFailure] whose detail is the exception's class: its message can quote the URL, and a
 * WebPush endpoint lets its holder push to the device.
 */
internal suspend fun pushHttpExchange(
    maxBodyBytes: Long,
    request: suspend () -> HttpStatement,
): PushHttpExchange = try {
    request().execute { response ->
        val body = if (maxBodyBytes == 0L) "" else {
            response.bodyAsChannel().readRemaining(maxBodyBytes).readByteArray().decodeToString()
        }
        PushHttpExchange.Answered(response.status.value, body)
    }
} catch (e: CancellationException) {
    throw e
} catch (_: NonPublicAddressException) {
    PushHttpExchange.Failed(PushSendResult.TokenUnregistered)
} catch (e: Exception) {
    PushHttpExchange.Failed(PushSendResult.TransientFailure(statusCode = null, detail = e::class.simpleName))
}

/** The JSON object in [text], or null. Never the parser's exception: its message quotes the input around the error. */
internal fun parseJsonObject(text: String): JsonObject? = try {
    Json.parseToJsonElement(text) as? JsonObject
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}
