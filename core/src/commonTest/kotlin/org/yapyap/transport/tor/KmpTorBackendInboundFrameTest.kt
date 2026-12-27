package org.yapyap.transport.tor

import io.ktor.network.sockets.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.io.IOException
import kotlinx.io.files.Path
import org.yapyap.protocol.TorEndpoint
import org.yapyap.transport.tor.backend.KmpTorBackend
import org.yapyap.transport.tor.backend.ReachabilityProof
import org.yapyap.transport.tor.backend.TOR_PROBE_NONCE_SIZE
import org.yapyap.transport.tor.backend.TOR_TRANSPORT_FRAME_MAGIC
import org.yapyap.transport.tor.backend.TorBackendConfig
import org.yapyap.transport.tor.backend.acceptConnections
import org.yapyap.transport.tor.backend.awaitReachabilityProof
import org.yapyap.transport.tor.backend.handleTorConnection
import org.yapyap.transport.tor.backend.writeTorProbe
import org.yapyap.transport.tor.backend.writeTorStreamHello
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Loopback-only tests for [KmpTorBackend.handleInboundConnection]: no Tor process is
 * started, so these run in the default suite (unlike `*TorRealBackendTransportIntegrationTest`).
 *
 * Covers the teardown race where an in-flight frame read is cancelled by backend shutdown:
 * cancellation must propagate as [CancellationException]. Any other failure ends only that
 * connection: nothing above the handler catches it, and on Android it would end the app.
 */
class KmpTorBackendInboundFrameTest {

    private fun backendUnderTest() = KmpTorBackend(
        torStateRootPath = Path("unused-backend-root"),
        config = MutableStateFlow(TorBackendConfig()),
    )

    @Test
    fun cancelledMidFrameRead_rethrowsCancellation() = loopbackTest {
        val backend = backendUnderTest()
        val (serverSide, peerOut) = socketPair()
        // Push the reader past the channel open into a blocked mid-frame read.
        peerOut.writeInt(TOR_TRANSPORT_FRAME_MAGIC)
        peerOut.flush()
        val reader = background.async { backend.handleInboundConnection(serverSide) }
        // Nothing tells when the read has blocked, so it is given time to.
        delay(500.milliseconds)
        reader.cancel()
        assertFailsWith<CancellationException> { reader.await() }
    }

    @Test
    fun validFrame_isEmitted() = loopbackTest {
        val backend = backendUnderTest()
        val (serverSide, peerOut) = socketPair()
        // Undispatched: the subscription is established before anything is
        // written, so the emission below always has a live collector.
        val collected = background.async(start = CoroutineStart.UNDISPATCHED) {
            backend.incomingFrames.first()
        }
        val host = "peer.onion".encodeToByteArray()
        val payload = byteArrayOf(1, 2, 3)
        peerOut.writeInt(TOR_TRANSPORT_FRAME_MAGIC)
        peerOut.writeByte(host.size.toByte())
        peerOut.writeFully(host)
        peerOut.writeShort(80.toShort())
        peerOut.writeInt(payload.size)
        peerOut.writeFully(payload)
        peerOut.flush()

        backend.handleInboundConnection(serverSide)
        val frame = collected.await()
        assertEquals("peer.onion", frame.source.onionAddress)
        assertEquals(80, frame.source.port)
        assertContentEquals(payload, frame.payload)
    }

    @Test
    fun probeThatCannotBeAnswered_isClosedWithoutAnError() = loopbackTest {
        val backend = backendUnderTest()
        val (serverSide, peerOut) = socketPair()
        // A socket hands its write channel out once, so the answer fails.
        serverSide.openWriteChannel()
        writeTorProbe(peerOut, ByteArray(TOR_PROBE_NONCE_SIZE))
        peerOut.flush()

        backend.handleInboundConnection(serverSide)
        serverSide.awaitClosed()
    }

    @Test
    fun onlyASessionStream_countsAsAPeer() = loopbackTest {
        suspend fun handedOff(write: suspend (ByteWriteChannel) -> Unit): Boolean {
            val (serverSide, peerOut) = socketPair()
            write(peerOut)
            peerOut.flush()
            return handleTorConnection(serverSide, 1024, MutableSharedFlow(), Channel(1), backendName = "Test")
        }

        assertTrue(handedOff { writeTorStreamHello(it, TorEndpoint("peer.onion", 80)) })
        assertFalse(handedOff { writeTorProbe(it, ByteArray(TOR_PROBE_NONCE_SIZE)) }, "our own probe")
        assertFalse(handedOff { it.writeInt(0xDEADBEEF.toInt()) }, "an unknown start")
    }

    @Test
    fun peerStream_whileTheSelfDialHangs_provesTheOnionReachable() = loopbackTest {
        val backend = backendUnderTest()
        val (serverSide, peerOut) = socketPair()
        val proof = background.async(start = CoroutineStart.UNDISPATCHED) {
            awaitReachabilityProof(backend.peerStreamArrivals) { awaitCancellation() }
        }
        // The proof listens before the peer comes in.
        backend.peerStreamArrivals.subscriptionCount.first { it > 0 }
        writeTorStreamHello(peerOut, TorEndpoint("peer.onion", 80))
        peerOut.flush()

        backend.handleInboundConnection(serverSide)
        assertEquals(ReachabilityProof.PEER_STREAM, proof.await())
    }

    @Test
    fun failedAccept_goesOnUntilTheListenerIsClosed() = loopbackTest {
        val real = listen()
        var failures = 0
        val listener = object : ServerSocket by real {
            override suspend fun accept(): Socket =
                if (failures++ == 0) throw IOException("Too many open files") else real.accept()
        }
        val accepted = Channel<Socket>(Channel.UNLIMITED)
        val loop = background.launch {
            acceptConnections(listener, retryDelay = 10.milliseconds) { accepted.trySend(it) }
        }
        connect(portOf(real))
        accepted.receive().close()

        real.close()
        loop.join()
    }
}
