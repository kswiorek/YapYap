package org.yapyap.wiring

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.readByte
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readLine
import io.ktor.utils.io.writeByteArray
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** A port nothing listens on: only root may. */
private const val CLOSED_PORT = 1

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

    /**
     * A fetch around the proxy would look the host name up and fail for that, so the reason tells which way was tried.
     * A server of the test's own cannot tell: the system may connect to this device's addresses past any proxy.
     */
    @Test
    fun fetch_proxyDown_failsWithoutConnectingDirectly() = runBlocking {
        val result = torFetcher().fetch("http://no-such-host.invalid/", CLOSED_PORT, maxBytes = 100, 10.seconds)

        assertEquals(TorFetch.Failed("Could not connect to the server."), result)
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
        while (!input.readLine().isNullOrEmpty()) Unit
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
