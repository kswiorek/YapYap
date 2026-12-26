package org.yapyap.transport.tor

import io.ktor.network.selector.*
import io.ktor.network.sockets.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import kotlin.time.Duration.Companion.seconds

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

    private suspend fun CoroutineScope.withLoopbackPair(
        block: suspend (serverSide: Socket, peerOut: ByteWriteChannel) -> Unit,
    ) {
        val selector = SelectorManager(Dispatchers.IO)
        try {
            val server = aSocket(selector).tcp().bind("127.0.0.1", 0)
            try {
                val port = (server.localAddress as InetSocketAddress).port
                val accepted = async(Dispatchers.IO) { server.accept() }
                val peer = aSocket(selector).tcp().connect("127.0.0.1", port)
                try {
                    block(accepted.await(), peer.openWriteChannel(autoFlush = true))
                } finally {
                    peer.close()
                }
            } finally {
                server.close()
            }
        } finally {
            selector.close()
        }
    }

    @Test
    fun cancelledMidFrameRead_rethrowsCancellation() = runBlocking {
        val backend = backendUnderTest()
        withLoopbackPair { serverSide, peerOut ->
            // Push the reader past the channel open into a blocked mid-frame read.
            peerOut.writeInt(TOR_TRANSPORT_FRAME_MAGIC)
            peerOut.flush()
            val reader = async(Dispatchers.IO) { backend.handleInboundConnection(serverSide) }
            delay(500.milliseconds)
            reader.cancel()
            assertFailsWith<CancellationException> { reader.await() }
        }
    }

    @Test
    fun validFrame_isEmitted() = runBlocking {
        val backend = backendUnderTest()
        withLoopbackPair { serverSide, peerOut ->
            // Undispatched: the subscription is established before anything is
            // written, so the emission below always has a live collector.
            val collected = async(start = CoroutineStart.UNDISPATCHED) {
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

            withTimeout(10.seconds) {
                backend.handleInboundConnection(serverSide)
                val frame = collected.await()
                assertEquals("peer.onion", frame.source.onionAddress)
                assertEquals(80, frame.source.port)
                assertContentEquals(payload, frame.payload)
            }
        }
    }

    @Test
    fun connectionCutOffEarly_isClosedWithoutAnError() = runBlocking {
        val backend = backendUnderTest()
        withLoopbackPair { serverSide, peerOut ->
            peerOut.writeShort(1)
            peerOut.flushAndClose()

            withTimeout(10.seconds) {
                backend.handleInboundConnection(serverSide)
                serverSide.awaitClosed()
            }
        }
    }

    @Test
    fun unknownStart_isClosedWithoutAnError() = runBlocking {
        val backend = backendUnderTest()
        withLoopbackPair { serverSide, peerOut ->
            peerOut.writeInt(0xDEADBEEF.toInt())
            peerOut.flush()

            withTimeout(10.seconds) {
                backend.handleInboundConnection(serverSide)
                serverSide.awaitClosed()
            }
        }
    }

    @Test
    fun probeThatCannotBeAnswered_isClosedWithoutAnError() = runBlocking {
        val backend = backendUnderTest()
        withLoopbackPair { serverSide, peerOut ->
            // A socket hands its write channel out once, so the answer fails.
            serverSide.openWriteChannel()
            writeTorProbe(peerOut, ByteArray(TOR_PROBE_NONCE_SIZE))
            peerOut.flush()

            withTimeout(10.seconds) {
                backend.handleInboundConnection(serverSide)
                serverSide.awaitClosed()
            }
        }
    }

    @Test
    fun onlyASessionStream_countsAsAPeer() = runBlocking {
        suspend fun handedOff(write: suspend (ByteWriteChannel) -> Unit): Boolean {
            var result = false
            withLoopbackPair { serverSide, peerOut ->
                write(peerOut)
                peerOut.flush()
                result = withTimeout(10.seconds) {
                    handleTorConnection(serverSide, 1024, MutableSharedFlow(), Channel(1), backendName = "Test")
                }
                serverSide.close()
            }
            return result
        }

        assertTrue(handedOff { writeTorStreamHello(it, TorEndpoint("peer.onion", 80)) })
        assertFalse(handedOff { writeTorProbe(it, ByteArray(TOR_PROBE_NONCE_SIZE)) }, "our own probe")
        assertFalse(handedOff { it.writeInt(0xDEADBEEF.toInt()) }, "an unknown start")
    }

    @Test
    fun peerStream_whileTheSelfDialHangs_provesTheOnionReachable() = runBlocking {
        val backend = backendUnderTest()
        withLoopbackPair { serverSide, peerOut ->
            val proof = async(start = CoroutineStart.UNDISPATCHED) {
                awaitReachabilityProof(backend.peerStreamArrivals) { awaitCancellation() }
            }
            // The proof listens before the peer comes in.
            backend.peerStreamArrivals.subscriptionCount.first { it > 0 }
            writeTorStreamHello(peerOut, TorEndpoint("peer.onion", 80))
            peerOut.flush()

            withTimeout(10.seconds) {
                backend.handleInboundConnection(serverSide)
                assertEquals(ReachabilityProof.PEER_STREAM, proof.await())
            }
            serverSide.close()
        }
    }

    private companion object {
        /** Shared with [KmpTorBackend] via `TOR_TRANSPORT_FRAME_MAGIC`; kept here for readability. */
        @Suppress("unused")
        const val FRAME_MAGIC: Int = TOR_TRANSPORT_FRAME_MAGIC
    }

    @Test
    fun failedAccept_goesOnUntilTheListenerIsClosed() = runBlocking {
        val selector = SelectorManager(Dispatchers.IO)
        val real = aSocket(selector).tcp().bind("127.0.0.1", 0)
        try {
            var failures = 0
            val listener = object : ServerSocket by real {
                override suspend fun accept(): Socket =
                    if (failures++ == 0) throw IOException("Too many open files") else real.accept()
            }
            val accepted = Channel<Socket>(Channel.UNLIMITED)
            val loop = launch(Dispatchers.IO) {
                acceptConnections(listener, retryDelay = 10.milliseconds) { accepted.trySend(it) }
            }
            val port = (real.localAddress as InetSocketAddress).port
            aSocket(selector).tcp().connect("127.0.0.1", port).use {
                withTimeout(5.seconds) { accepted.receive() }.close()
            }

            real.close()
            withTimeout(5.seconds) { loop.join() }
        } finally {
            real.close()
            selector.close()
        }
    }
}
