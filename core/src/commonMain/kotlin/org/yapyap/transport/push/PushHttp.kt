package org.yapyap.transport.push

import io.ktor.client.HttpClient
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * The HTTP client the push senders share, on this platform's engine. The composition root builds one and closes it
 * on stop; tests give the senders one on Ktor's `MockEngine` instead.
 */
internal expect fun pushHttpClient(): HttpClient

/**
 * [pushHttpClient] for WebPush endpoints, which are URLs that members supply: it connects to public addresses only
 * ([isPublicAddress]), checked on the address it really connects to, and follows no redirect.
 */
internal expect fun webPushHttpClient(): HttpClient

/**
 * Runs [request] and reads its answer. A failure to get one (anything but cancellation) is a
 * [PushSendResult.TransientFailure] whose detail is the exception's class: its message can quote the URL, and a
 * WebPush endpoint lets its holder push to the device.
 */
internal suspend fun pushHttpExchange(request: suspend () -> HttpResponse): PushHttpExchange = try {
    val response = request()
    PushHttpExchange.Answered(response.status.value, response.bodyAsText())
} catch (e: CancellationException) {
    throw e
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
