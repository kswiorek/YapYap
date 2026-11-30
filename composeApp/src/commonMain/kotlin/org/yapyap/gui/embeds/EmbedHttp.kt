package org.yapyap.gui.embeds

import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*

/** A request the embed client refuses before or while sending: bad scheme, too many redirects, too large. */
class EmbedRefusedException(message: String) : Exception(message)

private const val MAX_REDIRECTS = 3

/** Says honestly who is asking; some sites refuse the library's default agent. */
private const val EMBED_USER_AGENT = "YapYap link preview"
private const val MAX_IMAGE_BYTES = 10L * 1024 * 1024

private val redirectStatuses = setOf(
    HttpStatusCode.MovedPermanently,
    HttpStatusCode.Found,
    HttpStatusCode.SeeOther,
    HttpStatusCode.TemporaryRedirect,
    HttpStatusCode.PermanentRedirect,
)

/**
 * The client for public web content behind link embeds (07-implementation-plan.md §7b): the
 * normal internet, never Tor or the core. Used by the image loader and [EmbedPreviews].
 *
 * Every hop must be http(s), at most [MAX_REDIRECTS] redirects are followed (Ktor's own redirect
 * plugin has no limit, so it is off), and an image response whose `Content-Length` exceeds 10 MB
 * is refused. A response without `Content-Length` cannot be capped here, because Coil reads
 * image bodies itself. [engine] is for tests; by default the platform engine is used.
 */
fun embedHttpClient(engine: HttpClientEngine? = null): HttpClient {
    val client = if (engine == null) HttpClient { configureEmbeds() } else HttpClient(engine) { configureEmbeds() }
    client.plugin(HttpSend).intercept { request -> followRedirects(request) }
    return client
}

private fun HttpClientConfig<*>.configureEmbeds() {
    followRedirects = false
    install(UserAgent) { agent = EMBED_USER_AGENT }
    install(HttpTimeout) {
        connectTimeoutMillis = 5_000
        requestTimeoutMillis = 10_000
    }
}

private suspend fun Sender.followRedirects(first: HttpRequestBuilder): HttpClientCall {
    var request = first
    var hops = 0
    while (true) {
        val protocol = request.url.protocol
        if (protocol != URLProtocol.HTTP && protocol != URLProtocol.HTTPS) {
            throw EmbedRefusedException("scheme ${protocol.name} is not allowed")
        }
        val call = execute(request)
        refuseOversizedImage(call.response)
        val location = call.response.headers[HttpHeaders.Location]
        if (call.response.status !in redirectStatuses || location == null) return call
        if (++hops > MAX_REDIRECTS) throw EmbedRefusedException("more than $MAX_REDIRECTS redirects")
        request = HttpRequestBuilder().takeFrom(request).apply { url.takeFrom(location) }
    }
}

private fun refuseOversizedImage(response: HttpResponse) {
    val isImage = response.headers[HttpHeaders.ContentType]?.startsWith("image/", ignoreCase = true) == true
    if (isImage && (response.contentLength() ?: 0L) > MAX_IMAGE_BYTES) {
        throw EmbedRefusedException("image larger than $MAX_IMAGE_BYTES bytes")
    }
}
