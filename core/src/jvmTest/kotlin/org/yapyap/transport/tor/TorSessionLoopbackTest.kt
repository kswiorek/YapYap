package org.yapyap.transport.tor

import io.ktor.network.selector.*
import io.ktor.network.sockets.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.MessageHeader
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.session.SessionPhase
import org.yapyap.transport.session.SessionStatus
import org.yapyap.transport.session.connectedKeys
import org.yapyap.transport.tor.backend.LoopbackTorBackend
import org.yapyap.transport.tor.backend.TOR_MAX_PAYLOAD_BYTES
import org.yapyap.transport.tor.backend.TorBackendConfig
import org.yapyap.transport.tor.backend.TorDuplex
import org.yapyap.transport.tor.backend.TorStreamRecord
import org.yapyap.transport.tor.backend.TorStreamRecordType
import org.yapyap.transport.tor.backend.readTorStreamRecord
import org.yapyap.transport.tor.backend.writeTorStreamRecord
import org.yapyap.transport.tor.transport.DefaultTorTransport
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/**
 * Tor sessions (long-lived streams) end to end over [LoopbackTorBackend]: real TCP on
 * 127.0.0.1 and the real record protocol, no Tor daemon, so these run in the default suite.
 */
class TorSessionLoopbackTest {

    private val config = MutableStateFlow(TorBackendConfig())

    private fun transport(cfg: MutableStateFlow<TorBackendConfig> = config) =
        DefaultTorTransport(LoopbackTorBackend(cfg), cfg)

    private fun envelope(payload: Byte = 1): BinaryEnvelope {
        val source = PeerId("0".repeat(64))
        val target = PeerId("1".repeat(64))
        return BinaryEnvelope(
            packetId = Uuid.random(),
            packetType = PacketType.MESSAGE,
            dispositionRequested = true,
            createdAt = epochSeconds(1_700_000_000L),
            expiresAt = epochSeconds(1_700_000_000L) + 1.hours,
            source = source,
            target = target,
            routingHeader = MessageHeader(origin = source, finalTarget = target).encode(),
            content = byteArrayOf(payload),
            signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
        )
    }

    private suspend fun DefaultTorTransport.awaitPhase(endpoint: TorEndpoint, phase: SessionPhase): SessionStatus =
        withTimeoutOrNull(10.seconds) { sessionStatesOf(endpoint).first { it.phase == phase } }
            ?: fail("${endpoint.onionAddress} never reached $phase; last state ${sessionStates.value[endpoint]}")

    private fun stopAll(vararg transports: DefaultTorTransport) = runBlocking {
        transports.forEach { runCatching { it.stop() } }
    }

    @Test
    fun openSession_connects_andCarriesEnvelopesBothWays(): Unit = runBlocking {
        val a = transport()
        val b = transport()
        try {
            a.start()
            val endpointB = b.start()

            a.openSession(endpointB)
            a.awaitPhase(endpointB, SessionPhase.CONNECTED)
            assertTrue(a.hasSession(endpointB))

            val sent = envelope(7)
            val atB = withTimeout(10.seconds) {
                val received =
                    async(start = CoroutineStart.UNDISPATCHED) { b.incoming.first { it.envelope.packetId == sent.packetId } }
                a.send(endpointB, sent)
                received.await()
            }
            val link = assertNotNull(atB.link, "a session envelope names the stream it came on")

            // B answers on that stream without dialing A (it has no session to A of its own).
            val reply = envelope(8)
            val atA = withTimeout(10.seconds) {
                val received =
                    async(start = CoroutineStart.UNDISPATCHED) { a.incoming.first { it.envelope.packetId == reply.packetId } }
                b.send(atB.source, reply, via = link)
                received.await()
            }
            assertEquals(endpointB, atA.source, "on our own dialed stream the source is the endpoint we dialed")
            assertNotNull(atA.link)
        } finally {
            stopAll(a, b)
        }
    }

    @Test
    fun inboundStream_isNoSession_untilAdopted(): Unit = runBlocking {
        val a = transport()
        val b = transport()
        try {
            val endpointA = a.start()
            val endpointB = b.start()
            a.openSession(endpointB)
            a.awaitPhase(endpointB, SessionPhase.CONNECTED)

            val first = envelope(1)
            val atB = withTimeout(10.seconds) {
                val received =
                    async(start = CoroutineStart.UNDISPATCHED) { b.incoming.first { it.envelope.packetId == first.packetId } }
                a.send(endpointB, first)
                received.await()
            }
            assertFalse(b.hasSession(endpointA), "an unauthenticated inbound stream is not a session")
            assertFalse(
                b.adoptInbound(atB.link!!, TorEndpoint("someone-else.onion", 80)),
                "only for the endpoint it claims"
            )

            assertTrue(b.adoptInbound(atB.link, endpointA))
            assertTrue(b.hasSession(endpointA))
            assertEquals(SessionPhase.CONNECTED, b.sessionStates.value[endpointA]?.phase)

            // B's own traffic to A now rides A's stream: it arrives on A's dialed link.
            val aLink = withTimeout(10.seconds) {
                val ping = envelope(2)
                val received =
                    async(start = CoroutineStart.UNDISPATCHED) { a.incoming.first { it.envelope.packetId == ping.packetId } }
                b.send(endpointA, ping)
                received.await().link
            }
            assertNotNull(aLink, "sent on the adopted stream, not as a one-shot frame")
        } finally {
            stopAll(a, b)
        }
    }

    @Test
    fun farEndStartedAgain_whileItsOldStreamLooksOpen_countsAsConnectedAnew(): Unit = runBlocking {
        val b = transport()
        val farEnd = LoopbackTorBackend(config)
        try {
            val endpointA = farEnd.start()
            val endpointB = b.start()

            suspend fun dialAndBeAdopted() {
                val hello = envelope()
                val arrived = withTimeout(10.seconds) {
                    val received =
                        async(start = CoroutineStart.UNDISPATCHED) { b.incoming.first { it.envelope.packetId == hello.packetId } }
                    val stream = farEnd.openStream(endpointB, budget = null)
                    writeTorStreamRecord(stream.output, TorStreamRecordType.DATA, hello.encode())
                    stream.output.flush()
                    received.await()
                }
                assertTrue(b.adoptInbound(arrived.link!!, endpointA))
            }

            dialAndBeAdopted()
            val ups = Channel<TorEndpoint>(Channel.UNLIMITED)
            val collecting = launch { b.sessionStates.connectedKeys().collect { ups.send(it) } }
            withTimeout(10.seconds) { assertEquals(endpointA, ups.receive()) }

            dialAndBeAdopted()
            withTimeout(10.seconds) { assertEquals(endpointA, ups.receive()) }
            collecting.cancel()
        } finally {
            stopAll(b)
            farEnd.stop()
        }
    }

    /** Dials [target] as this backend's device does and has [by] adopt the stream, as the router does after a ping. */
    private suspend fun LoopbackTorBackend.dialAndBeAdopted(
        target: TorEndpoint,
        by: DefaultTorTransport,
        self: TorEndpoint,
    ): TorDuplex = coroutineScope {
        val hello = envelope()
        val arrived = async(start = CoroutineStart.UNDISPATCHED) {
            by.incoming.first { it.envelope.packetId == hello.packetId }
        }
        val stream = openStream(target, budget = null)
        writeTorStreamRecord(stream.output, TorStreamRecordType.DATA, hello.encode())
        stream.output.flush()
        assertTrue(by.adoptInbound(arrived.await().link!!, self))
        stream
    }

    private suspend fun TorDuplex.awaitRecord(type: TorStreamRecordType): TorStreamRecord {
        while (true) readTorStreamRecord(input, TOR_MAX_PAYLOAD_BYTES).let { if (it.type == type) return it }
    }

    /** A started backend whose onion sorts higher than [than]: the link [than] dials is the one the pair keeps. */
    private suspend fun startedBackendAbove(than: TorEndpoint): LoopbackTorBackend {
        repeat(200) {
            val backend = LoopbackTorBackend(config)
            if (backend.start().onionAddress > than.onionAddress) return backend
            backend.stop()
        }
        fail("no port sorts above ${than.onionAddress}")
    }

    @Test
    fun farEndStartedAgain_itsOldStreamSilent_sendsTakeTheNewOne(): Unit = runBlocking {
        val b = transport()
        val endpointB = b.start()
        val farEnd = startedBackendAbove(endpointB)
        try {
            val endpointA = farEnd.publishedLocalEndpoint!!
            withTimeout(10.seconds) {
                b.openSession(endpointA)
                val old = farEnd.incomingStreams.first().duplex
                writeTorStreamRecord(old.output, TorStreamRecordType.ACCEPT)
                old.output.flush()
                b.awaitPhase(endpointA, SessionPhase.CONNECTED)

                val fresh = farEnd.dialAndBeAdopted(endpointB, by = b, self = endpointA)
                val sent = envelope(5)
                b.send(endpointA, sent)
                assertContentEquals(sent.encode(), fresh.awaitRecord(TorStreamRecordType.DATA).payload)
            }
        } finally {
            stopAll(b)
            farEnd.stop()
        }
    }

    @Test
    fun bothStreamsAlive_theOneDialedByTheLowerOnionIsKept(): Unit = runBlocking {
        val b = transport()
        val endpointB = b.start()
        val farEnd = startedBackendAbove(endpointB)
        try {
            val endpointA = farEnd.publishedLocalEndpoint!!
            withTimeout(10.seconds) {
                b.openSession(endpointA)
                val ours = farEnd.incomingStreams.first().duplex
                writeTorStreamRecord(ours.output, TorStreamRecordType.ACCEPT)
                ours.output.flush()
                val connected = b.awaitPhase(endpointA, SessionPhase.CONNECTED)

                farEnd.dialAndBeAdopted(endpointB, by = b, self = endpointA)
                // Asked whether it still lives, our stream answers and is the session again.
                ours.awaitRecord(TorStreamRecordType.ECHO)
                writeTorStreamRecord(ours.output, TorStreamRecordType.KEEPALIVE)
                ours.output.flush()
                b.sessionStatesOf(endpointA).first { it.connection == connected.connection }

                val sent = envelope(6)
                b.send(endpointA, sent)
                assertContentEquals(sent.encode(), ours.awaitRecord(TorStreamRecordType.DATA).payload)
            }
        } finally {
            stopAll(b)
            farEnd.stop()
        }
    }

    @Test
    fun sendWaitingOnADial_leavesOnTheStreamThePeerOpenedMeanwhile(): Unit = runBlocking {
        val b = transport()
        val endpointB = b.start()
        val farEnd = LoopbackTorBackend(config)
        try {
            val endpointA = farEnd.start()
            withTimeout(10.seconds) {
                val sent = envelope(9)
                // Never accepted, so the dial stays under way.
                val sending = async(start = CoroutineStart.UNDISPATCHED) { b.send(endpointA, sent) }
                farEnd.incomingStreams.first()

                val fresh = farEnd.dialAndBeAdopted(endpointB, by = b, self = endpointA)
                assertContentEquals(sent.encode(), fresh.awaitRecord(TorStreamRecordType.DATA).payload)
                sending.await()
            }
        } finally {
            stopAll(b)
            farEnd.stop()
        }
    }

    @Test
    fun farEndStopping_closesTheSession() = runBlocking {
        val a = transport()
        val b = transport()
        try {
            a.start()
            val endpointB = b.start()
            a.openSession(endpointB)
            a.awaitPhase(endpointB, SessionPhase.CONNECTED)

            b.stop()
            a.awaitPhase(endpointB, SessionPhase.CLOSED)
            assertFalse(a.hasSession(endpointB))
        } finally {
            stopAll(a, b)
        }
    }

    @Test
    fun dialToNobody_fails() = runBlocking {
        val a = transport()
        try {
            a.start()
            // A port nothing listens on (bound then released).
            val dead = TorEndpoint("loopback-${freePort()}.onion", 80)
            a.openSession(dead)
            val state = a.awaitPhase(dead, SessionPhase.FAILED)
            assertNotNull(state.reason)
            assertFalse(a.hasSession(dead))
        } finally {
            stopAll(a)
        }
    }

    @Test
    fun silentFarEnd_isClosedAfterTheIdleTimeout() = runBlocking {
        val fast = MutableStateFlow(
            TorBackendConfig(
                sessionKeepaliveInterval = 100.milliseconds,
                sessionIdleTimeout = 600.milliseconds,
                sessionResponseTimeout = 300.milliseconds,
            ),
        )
        val a = transport(fast)
        val selector = SelectorManager(Dispatchers.IO)
        val server = aSocket(selector).tcp().bind("127.0.0.1", 0)
        try {
            a.start()
            val port = (server.localAddress as InetSocketAddress).port
            // Accepts the stream and goes quiet forever: a peer whose machine vanished.
            val silent = launch(Dispatchers.IO) {
                val socket = server.accept()
                val output = socket.openWriteChannel(autoFlush = true)
                writeTorStreamRecord(output, TorStreamRecordType.ACCEPT)
                awaitCancellation()
            }
            val endpoint = TorEndpoint("loopback-$port.onion", 80)
            a.openSession(endpoint)
            a.awaitPhase(endpoint, SessionPhase.CONNECTED)
            val closed = a.awaitPhase(endpoint, SessionPhase.CLOSED)
            assertTrue(
                closed.reason.orEmpty().contains("nothing received"),
                "closed by the idle check: ${closed.reason}"
            )
            silent.cancel()
        } finally {
            stopAll(a)
            server.close()
            selector.close()
        }
    }

    @Test
    fun farEndThatStopsAnswering_isClosedSoonAfterASend_notAfterTheIdleTimeout() = runBlocking {
        val fast = MutableStateFlow(
            TorBackendConfig(
                sessionKeepaliveInterval = 10.seconds,
                sessionIdleTimeout = 1.hours,
                sessionResponseTimeout = 500.milliseconds,
            ),
        )
        val a = transport(fast)
        val selector = SelectorManager(Dispatchers.IO)
        val server = aSocket(selector).tcp().bind("127.0.0.1", 0)
        try {
            a.start()
            val port = (server.localAddress as InetSocketAddress).port
            // Accepts, then never reads or answers: its machine is gone but the stream looks open.
            val silent = launch(Dispatchers.IO) {
                val socket = server.accept()
                val output = socket.openWriteChannel(autoFlush = true)
                writeTorStreamRecord(output, TorStreamRecordType.ACCEPT)
                awaitCancellation()
            }
            val endpoint = TorEndpoint("loopback-$port.onion", 80)
            a.openSession(endpoint)
            a.awaitPhase(endpoint, SessionPhase.CONNECTED)

            a.send(endpoint, envelope())
            val closed = a.awaitPhase(endpoint, SessionPhase.CLOSED)
            assertTrue(closed.reason.orEmpty().contains("no answer"), "closed by the response check: ${closed.reason}")
            silent.cancel()
        } finally {
            stopAll(a)
            server.close()
            selector.close()
        }
    }

    @Test
    fun liveFarEnd_answersTheEcho_andTheSessionStays() = runBlocking {
        val fast = MutableStateFlow(
            TorBackendConfig(
                sessionKeepaliveInterval = 10.seconds,
                sessionIdleTimeout = 1.hours,
                sessionResponseTimeout = 500.milliseconds,
            ),
        )
        val a = transport(fast)
        val b = transport(fast)
        try {
            a.start()
            val endpointB = b.start()
            a.openSession(endpointB)
            a.awaitPhase(endpointB, SessionPhase.CONNECTED)

            // B never sends an envelope back (no ACK at this layer): only its echo answer.
            a.send(endpointB, envelope())
            delay(1_500.milliseconds)
            assertTrue(a.hasSession(endpointB), "the echo answer counts")
        } finally {
            stopAll(a, b)
        }
    }

    @Test
    fun bothSidesDialing_endUpOnOneStream_andStayConnected(): Unit = runBlocking {
        val a = transport()
        val b = transport()
        try {
            val endpointA = a.start()
            val endpointB = b.start()
            a.openSession(endpointB)
            b.openSession(endpointA)
            a.awaitPhase(endpointB, SessionPhase.CONNECTED)
            b.awaitPhase(endpointA, SessionPhase.CONNECTED)

            // Each side learns (by the upper layer's authentication) that the other's stream is real.
            suspend fun adoptFrom(
                receiver: DefaultTorTransport,
                sender: DefaultTorTransport,
                senderEndpoint: TorEndpoint,
                receiverEndpoint: TorEndpoint
            ) {
                val hello = envelope(9)
                val arrived = withTimeout(10.seconds) {
                    val received = async(start = CoroutineStart.UNDISPATCHED) {
                        receiver.incoming.first { it.envelope.packetId == hello.packetId }
                    }
                    sender.send(receiverEndpoint, hello)
                    received.await()
                }
                receiver.adoptInbound(arrived.link!!, senderEndpoint)
            }
            adoptFrom(b, a, endpointA, endpointB)
            adoptFrom(a, b, endpointB, endpointA)
            delay(300.milliseconds)

            assertTrue(a.hasSession(endpointB))
            assertTrue(b.hasSession(endpointA))
            val probe = envelope(3)
            withTimeout(10.seconds) {
                val received =
                    async(start = CoroutineStart.UNDISPATCHED) { b.incoming.first { it.envelope.packetId == probe.packetId } }
                a.send(endpointB, probe)
                received.await()
            }
        } finally {
            stopAll(a, b)
        }
    }

    @Test
    fun sendWithoutASession_dialsAStream_andTheReplyRidesIt(): Unit = runBlocking {
        val a = transport()
        val b = transport()
        try {
            a.start()
            val endpointB = b.start()
            assertFalse(a.hasSession(endpointB))

            val sent = envelope(5)
            val atB = withTimeout(10.seconds) {
                val received =
                    async(start = CoroutineStart.UNDISPATCHED) { b.incoming.first { it.envelope.packetId == sent.packetId } }
                a.send(endpointB, sent)
                received.await()
            }
            val link = assertNotNull(atB.link, "dialed on demand: a stream, not a one-shot frame")

            val reply = envelope(6)
            withTimeout(10.seconds) {
                val received =
                    async(start = CoroutineStart.UNDISPATCHED) { a.incoming.first { it.envelope.packetId == reply.packetId } }
                b.send(atB.source, reply, via = link)
                received.await()
            }
        } finally {
            stopAll(a, b)
        }
    }

    @Test
    fun sendToNobody_throwsTheDialFailure() = runBlocking {
        val a = transport()
        try {
            a.start()
            val dead = TorEndpoint("loopback-${freePort()}.onion", 80)
            assertFails { withTimeout(20.seconds) { a.send(dead, envelope()) } }
            assertFalse(a.hasSession(dead))
        } finally {
            stopAll(a)
        }
    }

    @Test
    fun linksNobodyAskedFor_closeOnceUnused_requestedOnesStay() = runBlocking {
        val fast = MutableStateFlow(
            TorBackendConfig(
                sessionKeepaliveInterval = 100.milliseconds,
                sessionIdleTimeout = 5.seconds,
                sessionResponseTimeout = 2.seconds,
                transientLinkIdleTimeout = 500.milliseconds,
            ),
        )
        val a = transport(fast)
        // B's end is transient too; were its timeout the same, either end could close first.
        val b = transport(MutableStateFlow(fast.value.copy(transientLinkIdleTimeout = 1.minutes)))
        val c = transport(fast)
        try {
            val endpointA = a.start()
            val endpointB = b.start()
            val endpointC = c.start()

            a.send(endpointB, envelope())            // on demand: transient
            a.openSession(endpointC)                 // asked for: kept
            a.awaitPhase(endpointC, SessionPhase.CONNECTED)
            assertTrue(a.hasSession(endpointB))
            // C's end is unadopted (so transient) until the upper layer authenticates A on it.
            val hello = envelope(7)
            val atC = withTimeout(10.seconds) {
                val received =
                    async(start = CoroutineStart.UNDISPATCHED) { c.incoming.first { it.envelope.packetId == hello.packetId } }
                a.send(endpointC, hello)
                received.await()
            }
            assertTrue(c.adoptInbound(atC.link!!, endpointA))

            val closed = a.awaitPhase(endpointB, SessionPhase.CLOSED)
            assertTrue(closed.reason.orEmpty().contains("transient"), "closed as unused: ${closed.reason}")
            delay(1_000.milliseconds)
            assertTrue(a.hasSession(endpointC), "a requested session outlives the transient timeout")
        } finally {
            stopAll(a, b, c)
        }
    }

    @Test
    fun unadoptedInboundStreams_areCapped(): Unit = runBlocking {
        val capped = MutableStateFlow(TorBackendConfig(maxUnadoptedInbound = 2))
        val hub = transport(capped)
        val dialers = List(3) { transport() }
        try {
            val endpointHub = hub.start()
            dialers.forEach { it.start() }
            dialers.take(2).forEach { dialer ->
                dialer.openSession(endpointHub)
                dialer.awaitPhase(endpointHub, SessionPhase.CONNECTED)
            }
            dialers[2].openSession(endpointHub)
            val refused = dialers[2].awaitPhase(endpointHub, SessionPhase.FAILED)
            assertNotNull(refused.reason)
        } finally {
            stopAll(hub, *dialers.toTypedArray())
        }
    }

    /**
     * The scenario the session design exists for: one device fanning a packet out to 40
     * peers, a quarter of which are gone. With sessions held open, the live peers get it
     * in about one write each, and the dead ones cost nothing at send time.
     */
    @Test
    fun fanOutToFortyPeers_withDeadOnesMixedIn_isNotHeldUp() = runBlocking {
        val hub = transport()
        val peers = List(30) { transport() }
        try {
            hub.start()
            val live = peers.map { it.start() }
            val dead = List(10) { TorEndpoint("loopback-${freePort()}.onion", 80) }
            (live + dead).forEach { hub.openSession(it) }
            live.forEach { hub.awaitPhase(it, SessionPhase.CONNECTED) }
            dead.forEach { hub.awaitPhase(it, SessionPhase.FAILED) }

            val packet = envelope(42)
            val arrivals = peers.map { peer ->
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(10.seconds) { peer.incoming.first { it.envelope.packetId == packet.packetId } }
                }
            }
            val started = TimeSource.Monotonic.markNow()
            (live + dead).filter { hub.hasSession(it) }.map { endpoint ->
                async { hub.send(endpoint, packet) }
            }.awaitAll()
            arrivals.awaitAll()
            val elapsed = started.elapsedNow()
            println("fan-out to ${live.size} live peers (${dead.size} dead skipped): $elapsed")
            assertTrue(elapsed < 2.seconds, "fan-out took $elapsed")
        } finally {
            stopAll(hub, *peers.toTypedArray())
        }
    }

    private fun freePort(): Int = runBlocking {
        val selector = SelectorManager(Dispatchers.IO)
        val socket = aSocket(selector).tcp().bind("127.0.0.1", 0)
        val port = (socket.localAddress as InetSocketAddress).port
        socket.close()
        selector.close()
        port
    }
}
