package org.yapyap.transport.push

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException

internal actual fun pushHttpClient(): HttpClient = HttpClient(OkHttp)

internal actual fun webPushHttpClient(): HttpClient = HttpClient(OkHttp) {
    followRedirects = false
    engine {
        config {
            followRedirects(false)
            followSslRedirects(false)
            // A proxy would connect in our place, past both checks below.
            proxy(Proxy.NO_PROXY)
            dns(PublicDns)
            addNetworkInterceptor(PublicPeerOnly)
        }
    }
}

/** Resolves a name to its public addresses only, so nothing else is ever connected to. */
private object PublicDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        Dns.SYSTEM.lookup(hostname).filter { isPublicAddress(it.address) }
            .ifEmpty { throw UnknownHostException("the host has no public address") }
}

/** Refuses the peer of a URL that names an address itself, which is never looked up, before anything is sent to it. */
private object PublicPeerOnly : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val peer = chain.connection()?.route()?.socketAddress?.address
        if (peer == null || !isPublicAddress(peer.address)) throw IOException("the host is not a public address")
        return chain.proceed(chain.request())
    }
}
