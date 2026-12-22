package org.yapyap.wiring

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The JVM fetcher against a stand-in for Tor: a SOCKS5 listener that plays the web server itself. */
class TorFetcherTest {
    private val socks = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val request = StringBuilder()

    @AfterTest
    fun cleanUp() = socks.close()

    private fun fetch(
        url: String = "http://policy.example/network.toml",
        timeout: Duration = 5.seconds,
        maxBytes: Int = 1000,
        body: Sequence<String> = emptySequence(),
    ): TorFetch = runBlocking {
        val serving = launch(Dispatchers.IO) { runCatching { serveOnce(body) } }
        torFetcher().fetch(url, socks.localPort, maxBytes, timeout).also {
            socks.close()
            serving.join()
        }
    }

    private fun serveOnce(body: Sequence<String>) = socks.accept().use { client ->
        val input = DataInputStream(client.getInputStream())
        val output = client.getOutputStream()
        input.readByte()
        input.skipBytes(input.readUnsignedByte())
        output.write(byteArrayOf(5, 0))
        input.skipBytes(3)
        // 3: the host as a name, so no lookup left this device.
        assertEquals(3, input.readUnsignedByte())
        input.skipBytes(input.readUnsignedByte() + 2)
        output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        val lines = input.bufferedReader()
        generateSequence { lines.readLine() }.takeWhile { it.isNotEmpty() }.forEach { request.appendLine(it) }
        output.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".encodeToByteArray())
        for (part in body) {
            output.write(part.encodeToByteArray())
            output.flush()
        }
    }

    @Test
    fun fetch_returnsTheBody_andNamesOnlyTheApp() {
        assertEquals(TorFetch.Body("schema = 1"), fetch(body = sequenceOf("schema", " = 1")))
        assertTrue("User-Agent: YapYap\n" in request.toString(), request.toString())
    }

    @Test
    fun fetch_portOutOfRange_fails() {
        assertIs<TorFetch.Failed>(fetch(url = "https://policy.example:80800/network.toml"))
    }

    @Test
    fun fetch_bodyOverTheLimit_fails() {
        assertIs<TorFetch.Failed>(fetch(maxBytes = 10, body = sequenceOf("x".repeat(11))))
    }

    @Test
    fun fetch_bodyThatTricklesPastTheTimeout_fails() {
        val trickle = generateSequence { Thread.sleep(50); "x" }.take(200)
        assertIs<TorFetch.Failed>(fetch(timeout = 500.milliseconds, body = trickle))
    }
}
