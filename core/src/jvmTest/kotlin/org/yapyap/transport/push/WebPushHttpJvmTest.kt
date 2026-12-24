package org.yapyap.transport.push

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.post
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The WebPush client against servers on this machine, which stand for anything inside a member's network. */
class WebPushHttpJvmTest {

    private fun refusesWithoutConnecting(host: String) = ServerSocket(0).use { server ->
        server.soTimeout = 200
        webPushHttpClient().use { client ->
            assertFailsWith<NonPublicAddressException> {
                runBlocking { client.post("http://$host:${server.localPort}/up") }
            }
        }
        assertFailsWith<SocketTimeoutException>("nothing connects") { server.accept() }
    }

    @Test
    fun post_loopbackName_isRefused() {
        refusesWithoutConnecting("localhost")
    }

    @Test
    fun post_loopbackAddressInTheUrl_isRefused() {
        refusesWithoutConnecting("127.0.0.1")
    }

    @Test
    fun post_mappedLoopbackAddressInTheUrl_isRefused() {
        refusesWithoutConnecting("[::ffff:127.0.0.1]")
    }

    @Test
    fun post_answeredWithARedirect_isNotFollowed() {
        val paths = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                paths += exchange.requestURI.path
                exchange.responseHeaders.add("Location", "/inside")
                exchange.sendResponseHeaders(307, -1)
                exchange.close()
            }
            start()
        }
        try {
            webPushHttpClient { it.isLoopbackAddress }.use { client ->
                val answer = runBlocking { client.post("http://127.0.0.1:${server.address.port}/up") }

                assertEquals(307, answer.status.value)
                assertEquals(listOf("/up"), paths)
            }
        } finally {
            server.stop(0)
        }
    }
}
