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
 * Refuses every request: an iPhone forwards for nobody, and Darwin's client offers no check of the address it connects
 * to.
 */
internal actual fun webPushHttpClient(): HttpClient = HttpClient(Darwin) {
    install(createClientPlugin("NoForwarding") { onRequest { _, _ -> throw NonPublicAddressException() } })
}

/**
 * Looks the host up before the request. Darwin looks it up again to connect, which is good enough for an endpoint the
 * user chose, but not for one a member supplies ([webPushHttpClient]).
 */
internal actual fun ownEndpointHttpClient(): HttpClient = HttpClient(Darwin) {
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
