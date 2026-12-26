@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.transport.push

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.api.createClientPlugin
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import org.yapyap.transport.ipAddress
import platform.posix.SOCK_STREAM
import platform.posix.addrinfo
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo

internal actual fun pushHttpClient(): HttpClient = HttpClient(Darwin)

/**
 * Looks the host up before the request, since Darwin's client offers no check of the address it connects to. Darwin looks
 * it up again to connect, so a hostile name server could answer that with a private address. That is accepted here: an
 * iPhone forwards for others only if its user turns `forwardUnifiedPush` on, and the private host would still need a
 * certificate for the endpoint's name.
 */
internal actual fun webPushHttpClient(): HttpClient = HttpClient(Darwin) {
    followRedirects = false
    install(
        createClientPlugin("PublicHostOnly") {
            onRequest { request, _ ->
                val addresses = withContext(Dispatchers.IO) { addressesOf(request.url.host) }
                // A name without any address is left to fail as one that can't be reached.
                if (!addresses.all(::isPublicAddress)) throw NonPublicAddressException()
            }
        },
    )
}

/** The IPv4 and IPv6 addresses of [host], a name or an address, in network byte order; empty when it has none. */
private fun addressesOf(host: String): List<ByteArray> = memScoped {
    val hints = alloc<addrinfo> { ai_socktype = SOCK_STREAM }
    val first = allocPointerTo<addrinfo>()
    if (getaddrinfo(host.removeSurrounding("[", "]"), null, hints.ptr, first.ptr) != 0) return emptyList()
    try {
        generateSequence(first.value) { it.pointed.ai_next }
            .mapNotNull { entry -> entry.pointed.ai_addr?.pointed?.let(::ipAddress) }
            .toList()
    } finally {
        freeaddrinfo(first.value)
    }
}
