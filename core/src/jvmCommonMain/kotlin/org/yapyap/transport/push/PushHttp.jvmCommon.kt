package org.yapyap.transport.push

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.Dns
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

internal actual fun pushHttpClient(): HttpClient = HttpClient(OkHttp)

internal actual fun webPushHttpClient(): HttpClient = webPushHttpClient { isPublicAddress(it.address) }

internal actual fun ownEndpointHttpClient(): HttpClient = webPushHttpClient()

/** [webPushHttpClient] connecting to the addresses [mayConnect] allows. */
internal fun webPushHttpClient(mayConnect: (InetAddress) -> Boolean): HttpClient = HttpClient(OkHttp) {
    followRedirects = false
    engine {
        config {
            followRedirects(false)
            followSslRedirects(false)
            // A proxy would connect in our place, past both checks below.
            proxy(Proxy.NO_PROXY)
            dns(AllowedDns(mayConnect))
            socketFactory(AllowedSockets(mayConnect))
        }
    }
}

/** Resolves a name to its allowed addresses only, so one that has both kinds is still reached. */
private class AllowedDns(private val mayConnect: (InetAddress) -> Boolean) : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        Dns.SYSTEM.lookup(hostname).filter(mayConnect).ifEmpty { throw NonPublicAddressException() }
}

/**
 * Sockets that refuse any other address before connecting. This is the check that holds for every connection: a URL
 * that names an address is never looked up.
 */
private class AllowedSockets(private val mayConnect: (InetAddress) -> Boolean) : SocketFactory() {
    override fun createSocket(): Socket = object : Socket() {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            val address = (endpoint as? InetSocketAddress)?.address
            if (address == null || !mayConnect(address)) throw NonPublicAddressException()
            super.connect(endpoint, timeout)
        }
    }

    // OkHttp creates its sockets unconnected; the forms that connect at once would pass the check by.
    override fun createSocket(host: String, port: Int): Socket = unsupported()
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = unsupported()
    override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        unsupported()

    private fun unsupported(): Nothing = throw UnsupportedOperationException("sockets are created unconnected")
}
