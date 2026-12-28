package org.yapyap.transport.tor

import io.ktor.network.selector.*
import io.ktor.network.sockets.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.transport.session.SessionPhase
import org.yapyap.transport.session.SessionStatus
import org.yapyap.transport.testEnvelope
import org.yapyap.transport.tor.backend.LoopbackTorBackend
import org.yapyap.transport.tor.backend.TOR_MAX_PAYLOAD_BYTES
import org.yapyap.transport.tor.backend.TorBackendConfig
import org.yapyap.transport.tor.backend.TorDuplex
import org.yapyap.transport.tor.backend.TorStreamRecord
import org.yapyap.transport.tor.backend.TorStreamRecordType
import org.yapyap.transport.tor.backend.readTorStreamRecord
import org.yapyap.transport.tor.backend.writeTorStreamRecord
import org.yapyap.transport.tor.transport.DefaultTorTransport
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Real TCP on 127.0.0.1 with everything a test opens on it: backends, transports, raw sockets and the coroutines that
 * serve them, all closed when the [loopbackTest] ends.
 */
internal class TorLoopback(
    private val config: TorBackendConfig,
    /** For servers and other work that runs until the test ends. */
    val background: CoroutineScope,
) {
    private val selector = SelectorManager(Dispatchers.Default)
    private val closers = mutableListOf<suspend () -> Unit>()

    fun backend(config: TorBackendConfig = this.config): LoopbackTorBackend =
        LoopbackTorBackend(MutableStateFlow(config)).also { backend -> closers += { backend.stop() } }

    /** Not started. */
    fun transport(config: TorBackendConfig = this.config): DefaultTorTransport {
        val flow = MutableStateFlow(config)
        return DefaultTorTransport(LoopbackTorBackend(flow), flow).also { transport -> closers += { transport.stop() } }
    }

    suspend fun listen(): ServerSocket =
        aSocket(selector).tcp().bind("127.0.0.1", 0).also { server -> closers += { server.close() } }

    suspend fun connect(port: Int): Socket =
        aSocket(selector).tcp().connect("127.0.0.1", port).also { socket -> closers += { socket.close() } }

    fun portOf(server: ServerSocket): Int = (server.localAddress as InetSocketAddress).port

    /** A port nothing listens on: bound, then released. */
    suspend fun freePort(): Int {
        val server = aSocket(selector).tcp().bind("127.0.0.1", 0)
        return portOf(server).also { server.close() }
    }

    /** The accepted end of a new connection, and what the dialing end writes into it. */
    suspend fun socketPair(): Pair<Socket, ByteWriteChannel> {
        val server = listen()
        val accepted = background.async { server.accept() }
        val peer = connect(portOf(server))
        val serverSide = accepted.await()
        closers += { serverSide.close() }
        return serverSide to peer.openWriteChannel(autoFlush = true)
    }

    /** A peer that accepts one stream and then never reads or writes again, as a machine that vanished would. */
    suspend fun silentPeer(): TorEndpoint {
        val server = listen()
        background.launch {
            val output = server.accept().openWriteChannel(autoFlush = true)
            writeTorStreamRecord(output, TorStreamRecordType.ACCEPT)
            awaitCancellation()
        }
        return TorEndpoint("loopback-${portOf(server)}.onion", 80)
    }

    suspend fun awaitPhase(of: DefaultTorTransport, endpoint: TorEndpoint, phase: SessionPhase): SessionStatus =
        withTimeoutOrNull(WAIT) { of.sessionStatesOf(endpoint).first { it.phase == phase } }
            ?: fail("${endpoint.onionAddress} never reached $phase; last state ${of.sessionStates.value[endpoint]}")

    /** Real time passes and the session with [endpoint] is not closed in it. */
    suspend fun assertStaysOpen(of: DefaultTorTransport, endpoint: TorEndpoint, window: Duration) {
        assertNull(withTimeoutOrNull(window) { of.sessionStatesOf(endpoint).first { it.phase == SessionPhase.CLOSED } })
        assertTrue(of.hasSession(endpoint))
    }

    /** What [receiver] takes in as [envelope] once [send] has sent it. */
    suspend fun received(
        receiver: DefaultTorTransport,
        envelope: BinaryEnvelope,
        send: suspend () -> Unit,
    ): TorIncomingEnvelope = coroutineScope {
        val arrived = async(start = CoroutineStart.UNDISPATCHED) {
            receiver.incoming.first { it.envelope.packetId == envelope.packetId }
        }
        send()
        withTimeoutOrNull(WAIT) { arrived.await() } ?: fail("the envelope never arrived")
    }

    /** Dials [target] as the device of [from] does, and has [by] adopt the stream, as the router does after a ping. */
    suspend fun dialAndBeAdopted(
        from: LoopbackTorBackend,
        target: TorEndpoint,
        by: DefaultTorTransport,
        self: TorEndpoint,
    ): TorDuplex {
        val hello = testEnvelope()
        lateinit var stream: TorDuplex
        val arrived = received(by, hello) {
            stream = from.openStream(target, budget = null)
            writeTorStreamRecord(stream.output, TorStreamRecordType.DATA, hello.encode())
            stream.output.flush()
        }
        assertTrue(by.adoptInbound(arrived.link!!, self))
        return stream
    }

    suspend fun awaitRecord(stream: TorDuplex, type: TorStreamRecordType): TorStreamRecord {
        while (true) readTorStreamRecord(stream.input, TOR_MAX_PAYLOAD_BYTES).let { if (it.type == type) return it }
    }

    suspend fun close() {
        closers.asReversed().forEach { runCatching { it() } }
        background.cancel()
        selector.close()
    }

    private companion object {
        val WAIT = 10.seconds
    }
}

internal fun loopbackTest(
    config: TorBackendConfig = TorBackendConfig(),
    block: suspend TorLoopback.() -> Unit,
) = runBlocking(Dispatchers.Default) {
    val loopback = TorLoopback(config, CoroutineScope(coroutineContext + Job(coroutineContext.job)))
    try {
        withTimeout(60.seconds) { loopback.block() }
    } finally {
        loopback.close()
    }
}
