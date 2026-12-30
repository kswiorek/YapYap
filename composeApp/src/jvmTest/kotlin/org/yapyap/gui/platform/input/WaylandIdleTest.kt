package org.yapyap.gui.platform.input

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** [WaylandIdle] against a compositor that speaks just enough of the wire protocol. */
class WaylandIdleTest {
    private val dir: Path = Files.createTempDirectory("yapyap-wayland")
    private val socket: Path = dir.resolve("wayland-test")

    @AfterTest
    fun cleanUp() {
        Files.deleteIfExists(socket)
        Files.deleteIfExists(dir)
    }

    /** Input in the app itself: none for long, unless a test says otherwise. */
    private val idleHere = MutableStateFlow(true)
    private val here = object : IdleSource {
        override suspend fun available() = true
        override fun idle(after: Duration): Flow<Boolean> = idleHere
    }

    private class Request(val objectId: Int, val opcode: Int, val body: ByteBuffer)

    private fun SocketChannel.fully(size: Int): ByteBuffer {
        val buffer = ByteBuffer.allocate(size).order(ByteOrder.nativeOrder())
        while (buffer.hasRemaining()) check(read(buffer) >= 0) { "closed" }
        return buffer.flip()
    }

    private fun SocketChannel.request(): Request {
        val header = fully(8)
        val objectId = header.getInt()
        val second = header.getInt()
        return Request(objectId, second and 0xFFFF, fully((second ushr 16) - 8))
    }

    private fun SocketChannel.event(objectId: Int, opcode: Int, body: ByteBuffer.() -> Unit = {}) {
        val message = ByteBuffer.allocate(256).order(ByteOrder.nativeOrder()).position(8)
        message.body()
        message.putInt(0, objectId).putInt(4, (message.position() shl 16) or opcode)
        message.flip()
        while (message.hasRemaining()) write(message)
    }

    private fun ByteBuffer.text(text: String) {
        val bytes = text.encodeToByteArray() + 0
        putInt(bytes.size).put(bytes)
        while (position() % 4 != 0) put(0)
    }

    /** Lists [globals] as the registry's names 1, 2, … and answers the sync. */
    private fun SocketChannel.listGlobals(globals: List<String>, version: Int = 1) {
        val registry = request().body.getInt()
        val callback = request().body.getInt()
        globals.forEachIndexed { index, name ->
            event(registry, 0) {
                putInt(index + 1)
                text(name)
                putInt(version)
            }
        }
        event(callback, 0) { putInt(0) }
    }

    private fun server(): ServerSocketChannel =
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).also { it.bind(UnixDomainSocketAddress.of(socket)) }

    @Test
    fun idle_compositorSaysIdledAndResumed_followsIt() = runBlocking {
        server().use { server ->
            val asked = async(Dispatchers.IO) {
                server.accept().use { client ->
                    client.listGlobals(listOf("wl_compositor", "wl_seat", "ext_idle_notifier_v1"))
                    val bound = List(2) { client.request().body.getInt() }
                    val notification = client.request().body
                    val id = notification.getInt()
                    val timeout = notification.getInt()
                    client.event(client.request().body.getInt(), 0) { putInt(0) } // the sync after it
                    client.event(id, 0)
                    client.event(id, 1)
                    runCatching { client.request() } // until the other side leaves
                    bound to timeout
                }
            }
            val states = withTimeout(10.seconds) { WaylandIdle(socket, here).idle(2.minutes).take(3).toList() }
            assertEquals(listOf(false, true, false), states)
            assertEquals(listOf(2, 3) to 120_000, withTimeout(10.seconds) { asked.await() })
        }
    }

    @Test
    fun idle_compositorMissesTheInput_inputInTheAppEndsIt() = runBlocking {
        server().use { server ->
            val serving = async(Dispatchers.IO) {
                server.accept().use { client ->
                    client.listGlobals(listOf("wl_seat", "ext_idle_notifier_v1"))
                    repeat(2) { client.request() }
                    val id = client.request().body.getInt()
                    client.event(client.request().body.getInt(), 0) { putInt(0) }
                    client.event(id, 0)
                    runCatching { client.request() }
                }
            }
            val states = withTimeout(10.seconds) {
                WaylandIdle(socket, here).idle(2.minutes).distinctUntilChanged()
                    .onEach { if (it) idleHere.value = false }.take(3).toList()
            }
            assertEquals(listOf(false, true, false), states)
            serving.await()
            Unit
        }
    }

    @Test
    fun idle_somethingKeepsTheScreenOnMeanwhile_inputEndsIt_andWatchingOnIsNotIdle() = runBlocking {
        server().use { server ->
            val asked = async(Dispatchers.IO) {
                server.accept().use { client ->
                    client.listGlobals(listOf("wl_seat", "ext_idle_notifier_v1"), version = 2)
                    repeat(2) { client.request() }
                    val byBoth = client.request()
                    val byInput = client.request()
                    val first = byBoth.body.getInt()
                    val input = byInput.body.getInt()
                    client.event(client.request().body.getInt(), 0) { putInt(0) }
                    client.event(first, 0)
                    client.event(input, 0)
                    // The user is back, which KWin tells only the one that goes by input alone.
                    client.event(input, 1)
                    val dropped = client.request()
                    val second = client.request().body.getInt()
                    // They watch without touching anything, then what kept the screen on ends.
                    client.event(input, 0)
                    client.event(second, 0)
                    runCatching { client.request() }
                    assertEquals(1 to 2, byBoth.opcode to byInput.opcode)
                    assertEquals(first to 0, dropped.objectId to dropped.opcode)
                }
            }
            // One for each event: only the last of the two that say nobody is there makes it so.
            val states = withTimeout(10.seconds) { WaylandIdle(socket, here).idle(2.minutes).take(6).toList() }
            assertEquals(listOf(false, false, true, false, false, true), states)
            asked.await()
        }
    }

    @Test
    fun available_compositorWithoutIdleNotifications_isFalse() = runBlocking {
        server().use { server ->
            val serving = async(Dispatchers.IO) { server.accept().use { it.listGlobals(listOf("wl_seat")) } }
            assertFalse(withTimeout(10.seconds) { WaylandIdle(socket, here).available() })
            serving.await()
        }
    }

    @Test
    fun available_noDisplay_isFalse() = runBlocking {
        assertFalse(WaylandIdle(null, here).available())
        assertFalse(WaylandIdle(socket, here).available())
        assertTrue(Files.notExists(socket))
    }

    @Test
    fun idle_compositorRefusesTheRequest_failsWithoutSayingAnything() = runBlocking {
        server().use { server ->
            val serving = async(Dispatchers.IO) {
                server.accept().use { client ->
                    client.listGlobals(listOf("wl_seat", "ext_idle_notifier_v1"))
                    val refused = List(3) { client.request() }.last().objectId
                    client.event(1, 0) {
                        putInt(refused)
                        putInt(0)
                        text("not for you")
                    }
                    runCatching { client.request() }
                }
            }
            val said = mutableListOf<Boolean>()
            assertFailsWith<IOException> { withTimeout(10.seconds) { WaylandIdle(socket, here).idle(2.minutes).collect { said += it } } }
            assertTrue(said.isEmpty())
            serving.await()
            Unit
        }
    }
}
