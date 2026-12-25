package org.yapyap.transport.tor

import org.yapyap.transport.tor.backend.TOR_MAX_PAYLOAD_BYTES
import io.ktor.network.selector.*
import io.ktor.network.sockets.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.MessageHeader
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.TransportException
import org.yapyap.transport.tor.backend.LoopbackTorBackend
import org.yapyap.transport.tor.backend.TOR_PROBE_NONCE_SIZE
import org.yapyap.transport.tor.backend.TorBackendConfig
import org.yapyap.transport.tor.backend.readExact
import org.yapyap.transport.tor.backend.writeTorProbe
import org.yapyap.transport.tor.backend.writeTorTransportFrame
import org.yapyap.transport.tor.transport.DefaultTorTransport
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Loopback-only tests for [LoopbackTorBackend]: real TCP to 127.0.0.1, no Tor process,
 * so these run in the default suite (unlike `*TorRealBackendTransportIntegrationTest`).
 */
class LoopbackTorBackendTest {

    private fun backendUnderTest() = LoopbackTorBackend(
        config = MutableStateFlow(TorBackendConfig()),
    )

    @Test
    fun start_advertisesDistinctLoopbackEndpoints() = runBlocking {
        val a = backendUnderTest()
        val b = backendUnderTest()
        try {
            val endpointA = a.start()
            val endpointB = b.start()
            for (endpoint in listOf(endpointA, endpointB)) {
                assertTrue(endpoint.onionAddress.endsWith(".onion"), "must stay onion-shaped")
                assertTrue(endpoint.onionAddress.startsWith("loopback-"), "must be recognizable as loopback")
                assertTrue(endpoint.port in 1..65535)
            }
            assertNotEquals(endpointA, endpointB, "two instances must get different ports")
        } finally {
            runCatching { a.stop() }
            runCatching { b.stop() }
        }
    }

    /** Raw connection to [target]'s listener (what an older build or our own probe sends). */
    private suspend fun <T> rawConnection(
        target: TorEndpoint,
        block: suspend (ByteReadChannel, ByteWriteChannel) -> T
    ): T {
        val selector = SelectorManager(Dispatchers.IO)
        val socket = aSocket(selector).tcp().connect("127.0.0.1", LoopbackTorBackend.loopbackPortFor(target))
        try {
            return block(socket.openReadChannel(), socket.openWriteChannel(autoFlush = false))
        } finally {
            socket.close()
            selector.close()
        }
    }

    @Test
    fun olderBuildsOneShotFrame_isStillReceived() = runBlocking {
        val backend = backendUnderTest()
        try {
            val endpoint = backend.start()
            val sender = TorEndpoint("olderbuild.onion", 80)
            val payload = byteArrayOf(0x0a, 0x0b, 0x0c)
            withTimeout(10.seconds) {
                val received = async(start = CoroutineStart.UNDISPATCHED) { backend.incomingFrames.first() }
                rawConnection(endpoint) { _, output ->
                    writeTorTransportFrame(output, sender, payload)
                    output.flush()
                }
                val frame = received.await()
                assertEquals(sender, frame.source)
                assertContentEquals(payload, frame.payload)
            }
        } finally {
            runCatching { backend.stop() }
        }
    }

    @Test
    fun selfProbe_getsItsNonceEchoedBack() = runBlocking {
        val backend = backendUnderTest()
        try {
            val endpoint = backend.start()
            val nonce = ByteArray(TOR_PROBE_NONCE_SIZE) { it.toByte() }
            val echoed = withTimeout(10.seconds) {
                rawConnection(endpoint) { input, output ->
                    writeTorProbe(output, nonce)
                    output.flush()
                    input.readExact(TOR_PROBE_NONCE_SIZE)
                }
            }
            assertContentEquals(nonce, echoed)
        } finally {
            runCatching { backend.stop() }
        }
    }

    /** Sends [start] and nothing more, then expects a closed connection, no uncaught error and a backend that goes on. */
    private fun brokenConnection_leavesTheBackendAccepting(start: ByteArray) = runBlocking {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        val backend = backendUnderTest()
        try {
            val endpoint = backend.start()
            val nonce = ByteArray(TOR_PROBE_NONCE_SIZE) { it.toByte() }
            withTimeout(10.seconds) {
                rawConnection(endpoint) { input, output ->
                    output.writeFully(start)
                    output.flushAndClose()
                    assertTrue(input.readBuffer().exhausted())
                }
                val echoed = rawConnection(endpoint) { input, output ->
                    writeTorProbe(output, nonce)
                    output.flush()
                    input.readExact(TOR_PROBE_NONCE_SIZE)
                }
                assertContentEquals(nonce, echoed)
            }
            // An uncaught error arrives just after the connection is closed.
            delay(200.milliseconds)
            assertEquals(emptyList(), uncaught.toList())
        } finally {
            runCatching { backend.stop() }
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    @Test
    fun connectionCutOffEarly_leavesTheBackendAccepting() =
        brokenConnection_leavesTheBackendAccepting(byteArrayOf(0, 1))

    @Test
    fun connectionWithUnknownStart_leavesTheBackendAccepting() =
        brokenConnection_leavesTheBackendAccepting(byteArrayOf(0x7e, 0x7e, 0x7e, 0x7e))

    @Test
    fun transportsOverLoopback_decodeBinaryEnvelope() = runBlocking {
        val backendA = backendUnderTest()
        val backendB = backendUnderTest()
        val transportA = DefaultTorTransport(backendA)
        val transportB = DefaultTorTransport(backendB)
        try {
            val endpointB = transportB.start()
            transportA.start()

            val out = BinaryEnvelope(
                packetId = Uuid.random(),
                packetType = PacketType.MESSAGE,
                dispositionRequested = true,
                createdAt = epochSeconds(1_700_000_000L),
                expiresAt = epochSeconds(1_700_000_000L) + 1.hours,
                source = PeerId("0".repeat(64)),
                target = PeerId("1".repeat(64)),
                routingHeader = MessageHeader(
                    origin = PeerId("0".repeat(64)),
                    finalTarget = PeerId("1".repeat(64)),
                ).encode(),
                content = byteArrayOf(0x01, 0x02),
                signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
            )
            val received = withTimeout(10.seconds) {
                transportA.send(endpointB, out)
                transportB.incoming.first()
            }
            assertEquals(out.packetId, received.envelope.packetId)
            assertContentEquals(out.content, received.envelope.content)
        } finally {
            runCatching { transportA.stop() }
            runCatching { transportB.stop() }
        }
    }

    @Test
    fun dialToNonLoopbackEndpoint_failsFast(): Unit = runBlocking {
        val backend = backendUnderTest()
        try {
            backend.start()
            val failure: TransportException.LoopbackError = assertFailsWith {
                withTimeout(10.seconds) {
                    backend.openStream(
                        TorEndpoint(
                            "realpeerxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx.onion",
                            80
                        )
                    )
                }
            }
            assertTrue(failure.message.orEmpty().isNotBlank())
        } finally {
            runCatching { backend.stop() }
        }
    }

    @Test
    fun dialToDeadPort_failsFastInsteadOfRetrying(): Unit = runBlocking {
        val backend = backendUnderTest()
        var dead: TorEndpoint? = null
        val probe = backendUnderTest()
        try {
            // Bind then release a port so nothing listens on it anymore.
            dead = probe.start()
            probe.stop()
            backend.start()
            val failure: TransportException.LoopbackError = assertFailsWith {
                withTimeout(10.seconds) {
                    backend.openStream(dead)
                }
            }
            assertTrue(failure.message.orEmpty().isNotBlank())
        } finally {
            runCatching { backend.stop() }
            runCatching { probe.stop() }
        }
    }

    @Test
    fun oversizeEnvelope_failsBeforeAnyDial(): Unit = runBlocking {
        val transport = DefaultTorTransport(backendUnderTest())
        try {
            transport.start()
            val tooBig = BinaryEnvelope(
                packetId = Uuid.random(),
                packetType = PacketType.MESSAGE,
                dispositionRequested = false,
                createdAt = epochSeconds(1_700_000_000L),
                expiresAt = epochSeconds(1_700_000_000L) + 1.hours,
                source = PeerId("0".repeat(64)),
                target = PeerId("1".repeat(64)),
                routingHeader = MessageHeader(
                    origin = PeerId("0".repeat(64)),
                    finalTarget = PeerId("1".repeat(64)),
                ).encode(),
                content = ByteArray(TOR_MAX_PAYLOAD_BYTES + 1),
                signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
            )
            assertFailsWith<TransportException.PayloadTooLarge> {
                transport.send(TorEndpoint("loopback-1.onion", 1), tooBig)
            }
        } finally {
            runCatching { transport.stop() }
        }
    }

    @Test
    fun dialAfterStop_fails(): Unit = runBlocking {
        val backend = backendUnderTest()
        try {
            val endpoint = backend.start()
            backend.stop()
            val failure: IllegalStateException = assertFailsWith {
                backend.openStream(endpoint)
            }
            assertTrue(failure.message.orEmpty().isNotBlank())
        } finally {
            runCatching { backend.stop() }
        }
    }
}
