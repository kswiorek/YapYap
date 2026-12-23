package org.yapyap.wiring

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import kotlin.time.TimeSource

/**
 * Both JVMs: a plain [HttpURLConnection] over a SOCKS [Proxy] (ktor's Java engine has no SOCKS support). With a SOCKS
 * proxy the JDK and Android hand the host name to the proxy unresolved, so Tor does the lookup.
 */
internal actual fun torFetcher(): TorFetcher = TorFetcher { url, socksPort, maxBytes, timeout ->
    runInterruptible(Dispatchers.IO) {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
        val connection = try {
            URI(url).toURL().openConnection(proxy) as HttpURLConnection
        } catch (e: Exception) {
            return@runInterruptible TorFetch.Failed("bad url: ${e.message}")
        }
        try {
            val deadline = TimeSource.Monotonic.markNow() + timeout
            val millis = timeout.inWholeMilliseconds.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
            connection.connectTimeout = millis
            connection.readTimeout = millis
            connection.useCaches = false
            // Android's own names the phone's model and build.
            connection.setRequestProperty("User-Agent", "YapYap")
            connection.instanceFollowRedirects = true
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) return@runInterruptible TorFetch.Failed("HTTP $status")
            val body = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    if (deadline.hasPassedNow()) return@runInterruptible TorFetch.Failed("not finished within $timeout")
                    val read = input.read(buffer)
                    if (read < 0) break
                    body.write(buffer, 0, read)
                    if (body.size() > maxBytes) {
                        return@runInterruptible TorFetch.Failed("larger than $maxBytes bytes")
                    }
                }
            }
            TorFetch.Body(body.toByteArray().decodeToString())
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            // Not only I/O: the JDK reports a port out of range as an IllegalArgumentException when it connects.
            TorFetch.Failed(e.message ?: e::class.simpleName ?: "I/O error")
        } finally {
            connection.disconnect()
        }
    }
}
