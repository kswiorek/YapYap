package org.yapyap.wiring

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.readByte
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readUTF8Line
import io.ktor.utils.io.writeByteArray
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.yapyap.transport.network.interfaceKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The system's HTTP client has no way out but the SOCKS proxy. */
class IosTorFetcherTest {
    @Test
    fun fetch_throughProxy_handsItTheHostNameUnresolved() = withServer { server ->
        val asked = async(Dispatchers.IO) { answerAsProxy(server, "hello") }

        val result = torFetcher().fetch("http://no-such-host.invalid/feed", port(server), maxBytes = 100, 10.seconds)

        assertEquals(TorFetch.Body("hello"), result)
        assertEquals("no-such-host.invalid", asked.await())
    }

    @Test
    fun fetch_bodyOverLimit_fails() = withServer { server ->
        val proxy = async(Dispatchers.IO) { answerAsProxy(server, "hello") }

        assertIs<TorFetch.Failed>(torFetcher().fetch("http://host.invalid/", port(server), maxBytes = 4, 10.seconds))
        proxy.await()
    }

    @Test
    fun fetch_proxyDown_failsWithoutConnectingDirectly() = withServer { server ->
        // The system never sends a loopback address to a proxy, so the server is asked for by the network's.
        val address = interfaceKeys().orEmpty().map { it.substringAfter('/') }.firstOrNull { ':' !in it }
        assertNotNull(address, "this test needs a network with an IPv4 address")
        val direct = async(Dispatchers.IO) { server.accept() }
        val closedPort = aSocket(SelectorManager(Dispatchers.IO)).tcp().bind("127.0.0.1", 0).run {
            port(this).also { close() }
        }

        val result = torFetcher().fetch("http://$address:${port(server)}/", closedPort, maxBytes = 100, 5.seconds)

        assertIs<TorFetch.Failed>(result)
        assertTrue(direct.isActive, "the server was reached without the proxy")
        direct.cancelAndJoin()
    }

    /** Takes one connection as a SOCKS5 proxy, answers the request sent through it with [body]; the host asked for. */
    private suspend fun answerAsProxy(server: ServerSocket, body: String): String {
        val socket = server.accept()
        val input = socket.openReadChannel()
        val output = socket.openWriteChannel(autoFlush = true)
        input.readByte()
        input.readByteArray(input.readByte().toInt())
        output.writeByteArray(byteArrayOf(5, 0))
        val request = input.readByteArray(4)
        assertEquals(3, request[3], "the address is a host name")
        val host = input.readByteArray(input.readByte().toInt()).decodeToString()
        input.readByteArray(2)
        output.writeByteArray(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        while (!input.readUTF8Line().isNullOrEmpty()) Unit
        output.writeStringUtf8("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body")
        output.flushAndClose()
        return host
    }

    private fun port(server: ServerSocket): Int = (server.localAddress as InetSocketAddress).port

    private fun withServer(test: suspend CoroutineScope.(ServerSocket) -> Unit) = runBlocking {
        val selector = SelectorManager(Dispatchers.IO)
        val server = aSocket(selector).tcp().bind("0.0.0.0", 0)
        try {
            test(server)
        } finally {
            server.close()
            selector.close()
        }
    }
}
