package org.yapyap.transport.tor

import io.ktor.network.sockets.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import org.yapyap.protocol.TorEndpoint
import org.yapyap.transport.TransportException
import org.yapyap.transport.testEnvelope
import org.yapyap.transport.tor.backend.LoopbackTorBackend
import org.yapyap.transport.tor.backend.TOR_MAX_PAYLOAD_BYTES
import org.yapyap.transport.tor.backend.TOR_PROBE_NONCE_SIZE
import org.yapyap.transport.tor.backend.readExact
import org.yapyap.transport.tor.backend.writeTorProbe
import org.yapyap.transport.tor.backend.writeTorTransportFrame
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Loopback-only tests for [LoopbackTorBackend]: real TCP to 127.0.0.1, no Tor process,
 * so these run in the default suite (unlike `*TorRealBackendTransportIntegrationTest`).
 * What a broken connection does to the backend is in `LoopbackTorBackendJvmTest`.
 */
class LoopbackTorBackendTest {

    @Test
    fun start_advertisesDistinctLoopbackEndpoints() = loopbackTest {
        val endpointA = backend().start()
        val endpointB = backend().start()
        for (endpoint in listOf(endpointA, endpointB)) {
            assertTrue(endpoint.onionAddress.endsWith(".onion"), "must stay onion-shaped")
            assertTrue(endpoint.onionAddress.startsWith("loopback-"), "must be recognizable as loopback")
            assertTrue(endpoint.port in 1..65535)
        }
        assertNotEquals(endpointA, endpointB, "two instances must get different ports")
    }

    @Test
    fun olderBuildsOneShotFrame_isStillReceived() = loopbackTest {
        val backend = backend()
        val endpoint = backend.start()
        val sender = TorEndpoint("olderbuild.onion", 80)
        val payload = byteArrayOf(0x0a, 0x0b, 0x0c)
        val received = background.async(start = CoroutineStart.UNDISPATCHED) { backend.incomingFrames.first() }
        val output = connect(LoopbackTorBackend.loopbackPortFor(endpoint)).openWriteChannel(autoFlush = false)
        writeTorTransportFrame(output, sender, payload)
        output.flush()

        val frame = received.await()
        assertEquals(sender, frame.source)
        assertContentEquals(payload, frame.payload)
    }

    @Test
    fun selfProbe_getsItsNonceEchoedBack() = loopbackTest {
        val endpoint = backend().start()
        val nonce = ByteArray(TOR_PROBE_NONCE_SIZE) { it.toByte() }
        val socket = connect(LoopbackTorBackend.loopbackPortFor(endpoint))
        val input = socket.openReadChannel()
        val output = socket.openWriteChannel(autoFlush = false)
        writeTorProbe(output, nonce)
        output.flush()
        assertContentEquals(nonce, input.readExact(TOR_PROBE_NONCE_SIZE))
    }

    @Test
    fun transportsOverLoopback_decodeBinaryEnvelope() = loopbackTest {
        val a = transport()
        val b = transport()
        val endpointB = b.start()
        a.start()

        val sent = testEnvelope(content = byteArrayOf(0x01, 0x02))
        val atB = received(b, sent) { a.send(endpointB, sent) }
        assertContentEquals(sent.content, atB.envelope.content)
    }

    @Test
    fun dialToNonLoopbackEndpoint_failsFast() = loopbackTest {
        val backend = backend()
        backend.start()
        val failure = assertFailsWith<TransportException.LoopbackError> {
            backend.openStream(TorEndpoint("realpeer${"x".repeat(48)}.onion", 80))
        }
        assertTrue(failure.message.orEmpty().isNotBlank())
    }

    @Test
    fun dialToDeadPort_failsFastInsteadOfRetrying() = loopbackTest {
        val backend = backend()
        backend.start()
        val dead = TorEndpoint("loopback-${freePort()}.onion", 80)
        val failure = assertFailsWith<TransportException.LoopbackError> { backend.openStream(dead) }
        assertTrue(failure.message.orEmpty().isNotBlank())
    }

    @Test
    fun oversizeEnvelope_failsBeforeAnyDial() = loopbackTest {
        val transport = transport()
        transport.start()
        assertFailsWith<TransportException.PayloadTooLarge> {
            transport.send(
                TorEndpoint("loopback-1.onion", 1),
                testEnvelope(content = ByteArray(TOR_MAX_PAYLOAD_BYTES + 1), dispositionRequested = false),
            )
        }
    }

    @Test
    fun dialAfterStop_fails() = loopbackTest {
        val backend = backend()
        val endpoint = backend.start()
        backend.stop()
        val failure = assertFailsWith<IllegalStateException> { backend.openStream(endpoint) }
        assertTrue(failure.message.orEmpty().isNotBlank())
    }
}
