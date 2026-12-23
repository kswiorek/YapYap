package org.yapyap.transport.push

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.post
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

/** The WebPush client against a server on this machine, which stands for anything inside a member's network. */
class WebPushHttpJvmTest {

    private val requests = AtomicInteger()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            requests.incrementAndGet()
            exchange.sendResponseHeaders(201, -1)
            exchange.close()
        }
        start()
    }
    private val client = webPushHttpClient()

    @AfterTest
    fun close() {
        client.close()
        server.stop(0)
    }

    private fun refuses(host: String) = runBlocking {
        assertFails { client.post("http://$host:${server.address.port}/up") }
        assertEquals(0, requests.get(), "nothing reaches the server")
    }

    @Test
    fun post_loopbackName_isRefused() = refuses("localhost")

    @Test
    fun post_loopbackAddressInTheUrl_isRefused() = refuses("127.0.0.1")

    @Test
    fun post_mappedLoopbackAddressInTheUrl_isRefused() = refuses("[::ffff:127.0.0.1]")

    @Test
    fun server_isReachableByAnOrdinaryClient() = runBlocking {
        pushHttpClient().use { it.post("http://127.0.0.1:${server.address.port}/up") }
        assertEquals(1, requests.get())
    }
}
