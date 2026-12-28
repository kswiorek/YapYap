@file:OptIn(BetaInteropApi::class)

package org.yapyap.wiring

import kotlinx.cinterop.BetaInteropApi
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableData
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.appendData
import platform.Foundation.create
import platform.Network.setProxyConfigurations
import platform.Network.nw_endpoint_create_host
import platform.Network.nw_proxy_config_create_socksv5
import platform.Network.nw_proxy_config_set_failover_allowed
import platform.darwin.NSObject
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.DurationUnit

/**
 * iOS: a session of its own per fetch, whose only way out is Tor's SOCKS proxy: the proxy looks the host name up, and
 * the system may not fall back to a direct connection when the proxy fails.
 */
internal actual fun torFetcher(): TorFetcher = TorFetcher { url, socksPort, maxBytes, timeout ->
    val address = NSURL.URLWithString(url) ?: return@TorFetcher TorFetch.Failed("bad url")
    val endpoint = nw_endpoint_create_host(TOR_SOCKS_HOST, socksPort.toString())
    val proxy = nw_proxy_config_create_socksv5(endpoint)
        ?: return@TorFetcher TorFetch.Failed("no SOCKS proxy on port $socksPort")
    nw_proxy_config_set_failover_allowed(proxy, false)
    fetch(address, sessionConfiguration(proxy, timeout), maxBytes)
}

private fun sessionConfiguration(proxy: Any, timeout: Duration): NSURLSessionConfiguration {
    val seconds = timeout.toDouble(DurationUnit.SECONDS)
    return NSURLSessionConfiguration.ephemeralSessionConfiguration.apply {
        setProxyConfigurations(listOf(proxy))
        timeoutIntervalForRequest = seconds
        timeoutIntervalForResource = seconds
        HTTPAdditionalHeaders = mapOf<Any?, Any?>("User-Agent" to TOR_FETCH_USER_AGENT)
    }
}

private suspend fun fetch(url: NSURL, configuration: NSURLSessionConfiguration, maxBytes: Int): TorFetch =
    suspendCancellableCoroutine { continuation ->
        val delegate = BoundedBody(maxBytes) { result -> if (continuation.isActive) continuation.resume(result) }
        val session = NSURLSession.sessionWithConfiguration(configuration, delegate, delegateQueue = null)
        continuation.invokeOnCancellation { session.invalidateAndCancel() }
        session.dataTaskWithURL(url).resume()
        // Lets the task finish, then lets go of the delegate.
        session.finishTasksAndInvalidate()
    }

/** Collects a response of at most [maxBytes] bytes and reports it, or why there is none, once. */
private class BoundedBody(
    private val maxBytes: Int,
    private val onDone: (TorFetch) -> Unit,
) : NSObject(), NSURLSessionDataDelegateProtocol {
    private val body = NSMutableData()
    private var tooLarge = false

    override fun URLSession(session: NSURLSession, dataTask: NSURLSessionDataTask, didReceiveData: NSData) {
        if (body.length + didReceiveData.length > maxBytes.toULong()) {
            tooLarge = true
            dataTask.cancel()
        } else {
            body.appendData(didReceiveData)
        }
    }

    override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
        val status = (task.response as? NSHTTPURLResponse)?.statusCode
        onDone(
            when {
                tooLarge -> TorFetch.Failed("larger than $maxBytes bytes")
                didCompleteWithError != null -> TorFetch.Failed(didCompleteWithError.localizedDescription)
                status != 200L -> TorFetch.Failed("HTTP $status")
                else -> NSString.create(body, NSUTF8StringEncoding)?.let { TorFetch.Body(it.toString()) }
                    ?: TorFetch.Failed("not text")
            },
        )
    }
}
