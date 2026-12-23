package org.yapyap.transport.webrtc

import org.yapyap.transport.webrtc.backend.WEBRTC_MAX_PAYLOAD_BYTES
import io.ktor.client.webrtc.WebRtc
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.MessageHeader
import org.yapyap.protocol.envelopes.WebRtcSessionId
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.protocol.envelopes.WebRtcSignalKind
import org.yapyap.testfixtures.NoOfferedIceServers
import org.yapyap.testfixtures.NoopMediaTracks
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.testWebRtcEngine
import org.yapyap.transport.TransportException
import org.yapyap.transport.network.NetworkChange
import org.yapyap.transport.network.NetworkMonitor
import org.yapyap.transport.network.NetworkState
import org.yapyap.transport.webrtc.backend.DefaultWebRtcBackend
import org.yapyap.transport.webrtc.backend.WebRtcBackendConfig
import org.yapyap.transport.webrtc.backend.WebRtcIceServerConfig
import org.yapyap.transport.webrtc.port.IceServerSource
import org.yapyap.transport.webrtc.transport.DefaultWebRtcTransport
import org.yapyap.transport.webrtc.types.OutgoingWebRtcSignal
import org.yapyap.transport.webrtc.types.WebRtcFileChannelEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/**
 * Two peer stacks (each target supplies its WebRTC engine) exchange OFFER/ANSWER/ICE via in-memory forwarding (no Tor/signaling server).
 * Data still uses the real WebRTC stack (ICE/STUN may hit the network).
 *
 * Enabled only with Gradle `-PintegrationTests=true` (see the test task filter in `core/build.gradle.kts`).
 */
class WebRtcInMemorySignalingIntegrationTest {

    @Test
    fun defaultWebRtcTransport_twoPeers_relayBootstrapSignals_andDeliverEnvelope() = runBlocking {
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))

        val config = MutableStateFlow(WebRtcBackendConfig())

        val engineA = testWebRtcEngine()
        val backendA = DefaultWebRtcBackend(config, engineA, networkMonitor = null, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers)
        val engineB = testWebRtcEngine()
        val backendB = DefaultWebRtcBackend(config, engineB, networkMonitor = null, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers)
        val alice = DefaultWebRtcTransport(backendA)
        val bob = DefaultWebRtcTransport(backendB)

        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val relayJobs = mutableListOf<Job>()
        try {
            alice.start(peerA)
            bob.start(peerB)

            relayJobs += relayScope.launch {
                alice.outgoingSignals.map { it.signal }.collect { sig ->
                    bob.handleSignal(sig)
                }
            }
            relayJobs += relayScope.launch {
                bob.outgoingSignals.map { it.signal }.collect { sig ->
                    alice.handleSignal(sig)
                }
            }

            val (received, envelope) =
                withTimeout(30L.seconds) {
                    coroutineScope {
                        val inbound = async {
                            bob.incomingEnvelopes.first { it.source == peerA }
                        }
                        yield()

                        alice.openSession(peerB)

                        alice.sessionStates.first {
                            it[peerB]?.phase == WebRtcSessionPhase.CONNECTED
                        }
                        bob.sessionStates.first {
                            it[peerA]?.phase == WebRtcSessionPhase.CONNECTED
                        }

                        val t0 = epochSeconds(1_800_000_000L)
                        val out =
                            BinaryEnvelope(
                                packetId = Uuid.random(),
                                packetType = PacketType.MESSAGE,
                                dispositionRequested = true,
                                createdAt = t0,
                                expiresAt = t0 + 1.hours,
                                source = peerA,
                                target = peerB,
                                routingHeader = MessageHeader(origin = peerA, finalTarget = peerB).encode(),
                                content = byteArrayOf(0x01, 0x02, 0x03, 0x04),
                                signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
                            )

                        sendEnvelopeWhenChannelReady(alice, peerB, out)

                        Pair(inbound.await(), out)
                    }
                }

            assertEquals(peerA, received.source)
            assertEquals(envelope.packetId, received.envelope.packetId)
            assertEquals(envelope.packetType, received.envelope.packetType)
            assertContentEquals(envelope.content, received.envelope.content)
        } finally {
            relayJobs.forEach { it.cancel() }
            relayScope.cancel()
            runCatching { alice.stop() }
            runCatching { bob.stop() }
            engineA.close()
            engineB.close()
        }
    }

    /** The native side refuses a TURN server without credentials, and with it every other server of the list. */
    @Test
    fun openSession_offeredServerTheNativeSideRefuses_stillOffersWithTheConfiguredOnes() = runBlocking<Unit> {
        val peerA = PeerId("a".repeat(64))
        val engine = testWebRtcEngine()
        val refused = listOf(WebRtcIceServerConfig(listOf("turn:relay.example:3478")))
        val alice = DefaultWebRtcTransport(
            DefaultWebRtcBackend(
                MutableStateFlow(WebRtcBackendConfig()),
                engine,
                networkMonitor = null,
                mediaTracks = NoopMediaTracks,
                iceServerSource = IceServerSource { refused },
            ),
        )
        try {
            assertFails {
                engine.createPeerConnection { iceServers = refused.map { WebRtc.IceServer(it.urls, it.username, it.password) } }
            }
            alice.start(peerA)
            withTimeout(20.seconds) {
                coroutineScope {
                    val offer = async { alice.outgoingSignals.first { it.signal.kind == WebRtcSignalKind.OFFER } }
                    yield()
                    alice.openSession(PeerId("b".repeat(64)))
                    offer.await()
                }
            }
        } finally {
            runCatching { alice.stop() }
            engine.close()
        }
    }

    /** What [DeviceService.IceServer.usable] lets through must be what the native side takes. */
    @Test
    fun usableIceServers_areAcceptedByTheNativeSide() = runBlocking {
        val engine = testWebRtcEngine()
        try {
            for (url in listOf(
                "stun:relay.example", "stun:10.0.0.1:3478", "stun:[2001:db8::1]:3478", "turn:relay.example",
                "turn:relay.example:3478?transport=udp", "turns:relay.example:5349?transport=tcp", "stun:my-host.example:65535",
            )) {
                val server = DeviceService.IceServer(listOf(url), "user", "secret")
                assertTrue(server.usable, url)
                engine.createPeerConnection {
                    iceServers = listOf(WebRtc.IceServer(server.urls, server.username, server.credential))
                }.close()
            }
        } finally {
            engine.close()
        }
    }

    /**
     * Delivers the largest envelope the configured limit admits
     * (`maxPayloadBytes - ENCODED_OVERHEAD_BYTES - routingHeader`). Retried with fresh packet ids: the first
     * seconds after connect can flap and eat one in-flight message, which router ACK/outbox
     * retry absorbs in production but a single-shot await cannot.
     */
    @Test
    fun defaultWebRtcTransport_twoPeers_deliversMaxSize() = runBlocking {
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))

        val config = MutableStateFlow(WebRtcBackendConfig())

        val engineA = testWebRtcEngine()
        val backendA = DefaultWebRtcBackend(config, engineA, networkMonitor = null, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers)
        val engineB = testWebRtcEngine()
        val backendB = DefaultWebRtcBackend(config, engineB, networkMonitor = null, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers)
        val alice = DefaultWebRtcTransport(backendA)
        val bob = DefaultWebRtcTransport(backendB)

        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val relayJobs = mutableListOf<Job>()

        val routingHeader = MessageHeader(origin = peerA, finalTarget = peerB).encode()
        val payload =
            ByteArray(size = WEBRTC_MAX_PAYLOAD_BYTES - BinaryEnvelope.ENCODED_OVERHEAD_BYTES - routingHeader.size) { (it % 251).toByte() }
        try {
            alice.start(peerA)
            bob.start(peerB)

            relayJobs += relayScope.launch {
                alice.outgoingSignals.map { it.signal }.collect { sig ->
                    bob.handleSignal(sig)
                }
            }
            relayJobs += relayScope.launch {
                bob.outgoingSignals.map { it.signal }.collect { sig ->
                    alice.handleSignal(sig)
                }
            }

            val (received, envelope) =
                withTimeout(120L.seconds) {
                    coroutineScope {
                        alice.openSession(peerB)

                        alice.sessionStates.first {
                            it[peerB]?.phase == WebRtcSessionPhase.CONNECTED
                        }
                        bob.sessionStates.first {
                            it[peerA]?.phase == WebRtcSessionPhase.CONNECTED
                        }

                        repeat(3) {
                            val candidate = BinaryEnvelope(
                                packetId = Uuid.random(),
                                packetType = PacketType.MESSAGE,
                                dispositionRequested = true,
                                createdAt = epochSeconds(1_800_000_000L),
                                expiresAt = epochSeconds(1_800_000_000L) + 1.hours,
                                source = peerA,
                                target = peerB,
                                routingHeader = routingHeader,
                                content = payload,
                                signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
                            )
                            sendEnvelopeWhenChannelReady(alice, peerB, candidate)
                            // Fresh subscription per attempt (replay covers already-delivered).
                            val got = try {
                                withTimeout(15.seconds) {
                                    bob.incomingEnvelopes.first {
                                        it.source == peerA && it.envelope.packetId == candidate.packetId
                                    }
                                }
                            } catch (e: TimeoutCancellationException) {
                                null
                            }
                            if (got != null) return@coroutineScope Pair(got, candidate)
                        }
                        error("Large envelope was not delivered in 3 attempts")
                    }
                }

            assertEquals(peerA, received.source)
            assertEquals(envelope.packetId, received.envelope.packetId)
            assertEquals(envelope.packetType, received.envelope.packetType)
            assertEquals(envelope.content.size, received.envelope.content.size)
            assertContentEquals(envelope.content, received.envelope.content)
        } finally {
            relayJobs.forEach { it.cancel() }
            relayScope.cancel()
            runCatching { alice.stop() }
            runCatching { bob.stop() }
            engineA.close()
            engineB.close()
        }
    }

    /**
     * Envelopes over the configured limit fail fast with [TransportException.PayloadTooLarge]
     * instead of being silently lost on the wire.
     */
    @Test
    fun defaultWebRtcTransport_twoPeers_rejectsOversizeEnvelopeFast() = runBlocking {
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))

        val config = MutableStateFlow(WebRtcBackendConfig())

        val engineA = testWebRtcEngine()
        val backendA = DefaultWebRtcBackend(config, engineA, networkMonitor = null, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers)
        val engineB = testWebRtcEngine()
        val backendB = DefaultWebRtcBackend(config, engineB, networkMonitor = null, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers)
        val alice = DefaultWebRtcTransport(backendA)
        val bob = DefaultWebRtcTransport(backendB)

        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val relayJobs = mutableListOf<Job>()

        // Payload alone hits the limit, so the encoded envelope exceeds it.
        val payload = ByteArray(size = WEBRTC_MAX_PAYLOAD_BYTES) { (it % 251).toByte() }
        try {
            alice.start(peerA)
            bob.start(peerB)

            relayJobs += relayScope.launch {
                alice.outgoingSignals.map { it.signal }.collect { sig ->
                    bob.handleSignal(sig)
                }
            }
            relayJobs += relayScope.launch {
                bob.outgoingSignals.map { it.signal }.collect { sig ->
                    alice.handleSignal(sig)
                }
            }

            alice.openSession(peerB)
            alice.sessionStates.first {
                it[peerB]?.phase == WebRtcSessionPhase.CONNECTED
            }

            val out = BinaryEnvelope(
                packetId = Uuid.random(),
                packetType = PacketType.MESSAGE,
                dispositionRequested = true,
                createdAt = epochSeconds(1_800_000_000L),
                expiresAt = epochSeconds(1_800_000_000L) + 1.hours,
                source = peerA,
                target = peerB,
                routingHeader = MessageHeader(origin = peerA, finalTarget = peerB).encode(),
                content = payload,
                signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
            )

            val failure = assertFailsWith<TransportException.PayloadTooLarge> {
                withTimeout(15.seconds) { alice.sendEnvelope(peerB, out) }
            }
            // The limit applies to the on-wire message (encoded envelope), not the payload.
            assertEquals(out.encode().size, failure.sizeBytes)
            assertEquals(WEBRTC_MAX_PAYLOAD_BYTES, failure.limitBytes)
        } finally {
            relayJobs.forEach { it.cancel() }
            relayScope.cancel()
            runCatching { alice.stop() }
            runCatching { bob.stop() }
            engineA.close()
            engineB.close()
        }
    }

    /**
     * The previously-silent transition: when one side tears its session down, the remote
     * side must observe a terminal state instead of sticking at CONNECTED forever. The
     * local close is orderly (deterministic CLOSED); the remote side gets no signal at
     * all, so whatever it observes arrives purely through channel/connection observers —
     * accept either terminal phase, since native stacks may report CLOSED or FAILED first.
     */
    @Test
    fun remoteClose_surfacesTerminalState() = runBlocking {
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))

        val config = MutableStateFlow(WebRtcBackendConfig())

        val engineA = testWebRtcEngine()
        val backendA = DefaultWebRtcBackend(config, engineA, networkMonitor = null, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers)
        val engineB = testWebRtcEngine()
        val backendB = DefaultWebRtcBackend(config, engineB, networkMonitor = null, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers)
        val alice = DefaultWebRtcTransport(backendA)
        val bob = DefaultWebRtcTransport(backendB)

        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val relayJobs = mutableListOf<Job>()
        try {
            alice.start(peerA)
            bob.start(peerB)

            relayJobs += relayScope.launch {
                alice.outgoingSignals.map { it.signal }.collect { sig ->
                    bob.handleSignal(sig)
                }
            }
            relayJobs += relayScope.launch {
                bob.outgoingSignals.map { it.signal }.collect { sig ->
                    alice.handleSignal(sig)
                }
            }

            alice.openSession(peerB)
            withTimeout(30L.seconds) {
                alice.sessionStates.first {
                    it[peerB]?.phase == WebRtcSessionPhase.CONNECTED
                }
                bob.sessionStates.first {
                    it[peerA]?.phase == WebRtcSessionPhase.CONNECTED
                }
            }

            alice.closeSession(peerB)

            val (aliceState, bobState) = withTimeout(60L.seconds) {
                val aliceClosed = alice.sessionStates.first {
                    it[peerB]?.phase == WebRtcSessionPhase.CLOSED
                }
                val bobTerminal = bob.sessionStates.first {
                    val phase = it[peerA]?.phase
                    phase == WebRtcSessionPhase.CLOSED || phase == WebRtcSessionPhase.FAILED
                }
                aliceClosed to bobTerminal
            }
            assertEquals(WebRtcSessionPhase.CLOSED, aliceState[peerB]?.phase)
            val bobPhase = bobState[peerA]?.phase
            assertTrue(
                bobPhase == WebRtcSessionPhase.CLOSED || bobPhase == WebRtcSessionPhase.FAILED,
                "expected bob to observe a terminal state, got $bobPhase",
            )
        } finally {
            relayJobs.forEach { it.cancel() }
            relayScope.cancel()
            runCatching { alice.stop() }
            runCatching { bob.stop() }
            engineA.close()
            engineB.close()
        }
    }

    /**
     * A file channel opened by one side is adopted by the other (it must look reliable there), carries
     * frames both ways in order, and a remote close reports Removed only after the last frame arrived.
     */
    @Test
    fun fileChannel_carriesFramesBothWays_andRemovedFollowsTheLastFrame() = runBlocking {
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))

        val config = MutableStateFlow(WebRtcBackendConfig())
        val aliceEngine = testWebRtcEngine()
        val alice = DefaultWebRtcTransport(
            DefaultWebRtcBackend(
                config,
                aliceEngine,
                networkMonitor = null,
                mediaTracks = NoopMediaTracks,
                iceServerSource = NoOfferedIceServers
            )
        )
        val bobEngine = testWebRtcEngine()
        val bob = DefaultWebRtcTransport(
            DefaultWebRtcBackend(
                config,
                bobEngine,
                networkMonitor = null,
                mediaTracks = NoopMediaTracks,
                iceServerSource = NoOfferedIceServers
            )
        )

        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            alice.start(peerA)
            bob.start(peerB)
            relayScope.launch { alice.outgoingSignals.map { it.signal }.collect { bob.handleSignal(it) } }
            relayScope.launch { bob.outgoingSignals.map { it.signal }.collect { alice.handleSignal(it) } }

            alice.openSession(peerB)
            withTimeout(30L.seconds) {
                alice.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
                bob.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
            }

            val frameCount = 50
            withTimeout(30L.seconds) {
                coroutineScope {
                    val bobActive = async {
                        bob.fileChannelEvents.first { it is WebRtcFileChannelEvent.Active }.channel
                    }
                    val bobFrames = async { bob.incomingFileFrames.take(frameCount).toList() }
                    val bobRemoved = async {
                        bob.fileChannelEvents.first { it is WebRtcFileChannelEvent.Removed }.channel
                    }
                    yield()

                    val channel = alice.openFileChannel(peerB)
                    repeat(frameCount) { i -> alice.sendFileFrame(channel, byteArrayOf(i.toByte())) }

                    val inbound = bobActive.await()
                    assertEquals(channel.label, inbound.label)
                    assertEquals(peerA, inbound.peer)
                    assertEquals(
                        (0 until frameCount).map { it.toByte() },
                        bobFrames.await().map { it.payload.single() })

                    // And back, on the channel bob adopted.
                    val reply = async { alice.incomingFileFrames.first() }
                    yield()
                    bob.sendFileFrame(inbound, byteArrayOf(0x7f))
                    assertEquals(channel, reply.await().channel)

                    alice.closeFileChannel(channel)
                    assertEquals(inbound, bobRemoved.await())
                }
            }
        } finally {
            relayScope.cancel()
            runCatching { alice.stop() }
            runCatching { bob.stop() }
            aliceEngine.close()
            bobEngine.close()
        }
    }

    /**
     * A network change restarts ICE on the live session (a fresh ufrag in a new offer) instead of tearing it
     * down: the session never leaves CONNECTED and a file channel opened before carries frames after.
     */
    @Test
    fun networkSwitch_restartsIce_andKeepsTheSessionAndItsChannels() = runBlocking {
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))

        val config = MutableStateFlow(WebRtcBackendConfig())
        val network = MutableStateFlow(NetworkState(online = true, generation = 0, change = null))
        val monitor = object : NetworkMonitor {
            override val state: StateFlow<NetworkState> = network
        }
        val aliceEngine = testWebRtcEngine()
        val alice =
            DefaultWebRtcTransport(DefaultWebRtcBackend(config, aliceEngine, monitor, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers))
        val bobEngine = testWebRtcEngine()
        val bob = DefaultWebRtcTransport(
            DefaultWebRtcBackend(
                config,
                bobEngine,
                networkMonitor = null,
                mediaTracks = NoopMediaTracks,
                iceServerSource = NoOfferedIceServers
            )
        )

        val aliceOffers = MutableStateFlow<List<OutgoingWebRtcSignal>>(emptyList())
        val bobAnswers = MutableStateFlow<List<OutgoingWebRtcSignal>>(emptyList())
        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            alice.start(peerA)
            bob.start(peerB)
            relayScope.launch {
                alice.outgoingSignals.collect { outgoing ->
                    if (outgoing.signal.kind == WebRtcSignalKind.OFFER) aliceOffers.update { it + outgoing }
                    bob.handleSignal(outgoing.signal)
                }
            }
            relayScope.launch {
                bob.outgoingSignals.collect { outgoing ->
                    alice.handleSignal(outgoing.signal)
                    if (outgoing.signal.kind == WebRtcSignalKind.ANSWER) bobAnswers.update { it + outgoing }
                }
            }

            alice.openSession(peerB)
            withTimeout(30L.seconds) {
                alice.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
                bob.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
            }
            val aliceLeftConnected = MutableStateFlow(false)
            relayScope.launch {
                alice.sessionStates.collect {
                    if (it[peerB]?.phase != WebRtcSessionPhase.CONNECTED) aliceLeftConnected.value = true
                }
            }

            withTimeout(30L.seconds) {
                coroutineScope {
                    val frames = async { bob.incomingFileFrames.take(2).toList() }
                    yield()
                    val channel = alice.openFileChannel(peerB)
                    alice.sendFileFrame(channel, byteArrayOf(1))

                    val offersBefore = aliceOffers.value.size
                    val answersBefore = bobAnswers.value.size
                    network.value = NetworkState(online = true, generation = 1, change = NetworkChange.SWITCHED)
                    val restartOffer = aliceOffers.first { it.size > offersBefore }.last()
                    val restartAnswer = bobAnswers.first { it.size > answersBefore }.last()
                    assertTrue(
                        iceUfrag(restartOffer.signal.payload.decodeToString()) !=
                            iceUfrag(aliceOffers.value.first().signal.payload.decodeToString()),
                        "the network change must renegotiate with fresh ICE credentials",
                    )
                    assertFalse(aliceOffers.value.first().overSession, "a new session is signaled over Tor")
                    assertFalse(restartOffer.overSession, "an ICE restart's offer goes over Tor")
                    assertFalse(restartAnswer.overSession, "the answer to a remote ICE restart goes over Tor")

                    alice.sendFileFrame(channel, byteArrayOf(2))
                    assertEquals(listOf<Byte>(1, 2), frames.await().map { it.payload.single() })
                }
            }
            assertTrue(alice.hasSession(peerB))
            assertEquals(false, aliceLeftConnected.value, "an ICE restart must not report the session as down")
        } finally {
            relayScope.cancel()
            runCatching { alice.stop() }
            runCatching { bob.stop() }
            aliceEngine.close()
            bobEngine.close()
        }
    }

    /**
     * A session the remote closed is forgotten, not kept as a dead entry: opening it again builds a fresh
     * connection that carries envelopes.
     */
    @Test
    fun remotelyClosedSession_reopensAsAFreshConnection() = runBlocking {
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))

        val config = MutableStateFlow(WebRtcBackendConfig())
        val aliceEngine = testWebRtcEngine()
        val alice = DefaultWebRtcTransport(
            DefaultWebRtcBackend(
                config,
                aliceEngine,
                networkMonitor = null,
                mediaTracks = NoopMediaTracks,
                iceServerSource = NoOfferedIceServers
            )
        )
        val bobEngine = testWebRtcEngine()
        val bob = DefaultWebRtcTransport(
            DefaultWebRtcBackend(
                config,
                bobEngine,
                networkMonitor = null,
                mediaTracks = NoopMediaTracks,
                iceServerSource = NoOfferedIceServers
            )
        )

        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            alice.start(peerA)
            bob.start(peerB)
            relayScope.launch { alice.outgoingSignals.map { it.signal }.collect { bob.handleSignal(it) } }
            relayScope.launch { bob.outgoingSignals.map { it.signal }.collect { alice.handleSignal(it) } }

            alice.openSession(peerB)
            withTimeout(30L.seconds) {
                alice.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
                bob.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
            }

            alice.closeSession(peerB)
            withTimeout(60L.seconds) {
                bob.sessionStates.first {
                    val phase = it[peerA]?.phase
                    phase == WebRtcSessionPhase.CLOSED || phase == WebRtcSessionPhase.FAILED
                }
            }

            val received = withTimeout(30L.seconds) {
                coroutineScope {
                    val inbound = async { alice.incomingEnvelopes.first { it.source == peerB } }
                    yield()
                    bob.openSession(peerA)
                    bob.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
                    sendEnvelopeWhenChannelReady(bob, peerA, testEnvelope(peerB, peerA))
                    inbound.await()
                }
            }
            assertEquals(peerB, received.source)
        } finally {
            relayScope.cancel()
            runCatching { alice.stop() }
            runCatching { bob.stop() }
            aliceEngine.close()
            bobEngine.close()
        }
    }

    /**
     * ICE candidates that overtake their offer (e.g. on another Tor stream) are kept for the session the offer
     * creates. Bob's own candidates are dropped and Alice's offer is held back until after hers, so the
     * connection can only form if Bob kept the candidates that came first.
     */
    @Test
    fun iceCandidatesBeforeTheOffer_areKeptForTheSessionItCreates(): Unit = runBlocking {
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))

        val config = MutableStateFlow(WebRtcBackendConfig())
        val aliceEngine = testWebRtcEngine()
        val alice = DefaultWebRtcTransport(
            DefaultWebRtcBackend(
                config,
                aliceEngine,
                networkMonitor = null,
                mediaTracks = NoopMediaTracks,
                iceServerSource = NoOfferedIceServers
            )
        )
        val bobEngine = testWebRtcEngine()
        val bob = DefaultWebRtcTransport(
            DefaultWebRtcBackend(
                config,
                bobEngine,
                networkMonitor = null,
                mediaTracks = NoopMediaTracks,
                iceServerSource = NoOfferedIceServers
            )
        )

        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            alice.start(peerA)
            bob.start(peerB)
            val heldOffer = CompletableDeferred<WebRtcSignal>()
            val forwardedIce = MutableStateFlow(0)
            relayScope.launch {
                alice.outgoingSignals.map { it.signal }.collect { signal ->
                    when (signal.kind) {
                        WebRtcSignalKind.OFFER -> if (!heldOffer.complete(signal)) bob.handleSignal(signal)
                        WebRtcSignalKind.ICE -> {
                            bob.handleSignal(signal)
                            forwardedIce.update { it + 1 }
                        }

                        WebRtcSignalKind.ANSWER, WebRtcSignalKind.REFUSAL -> bob.handleSignal(signal)
                    }
                }
            }
            relayScope.launch {
                bob.outgoingSignals.map { it.signal }.collect { signal ->
                    if (signal.kind != WebRtcSignalKind.ICE) alice.handleSignal(signal)
                }
            }

            alice.openSession(peerB)
            withTimeout(30L.seconds) {
                val offer = heldOffer.await()
                forwardedIce.first { it > 0 }
                delay(500L.milliseconds) // let the rest of Alice's candidates overtake the offer too
                bob.handleSignal(offer)
                alice.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
                bob.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
            }
        } finally {
            relayScope.cancel()
            runCatching { alice.stop() }
            runCatching { bob.stop() }
            aliceEngine.close()
            bobEngine.close()
        }
    }

    /**
     * A first offer lost on the way (sent into a dead Tor link, say) is never answered: the session fails once
     * [WebRtcBackendConfig.answerTimeout] has passed, instead of holding the peer's slot, and the next open builds a
     * fresh session that connects.
     */
    @Test
    fun firstOfferLost_failsTheSessionAfterTheAnswerTimeout_andTheNextOpenConnects() = runBlocking {
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))

        val config = MutableStateFlow(WebRtcBackendConfig(answerTimeout = ANSWER_TIMEOUT))
        val aliceEngine = testWebRtcEngine()
        val alice = DefaultWebRtcTransport(
            DefaultWebRtcBackend(config, aliceEngine, networkMonitor = null, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers)
        )
        val bobEngine = testWebRtcEngine()
        val bob = DefaultWebRtcTransport(
            DefaultWebRtcBackend(config, bobEngine, networkMonitor = null, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers)
        )

        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            alice.start(peerA)
            bob.start(peerB)
            val firstOfferLost = CompletableDeferred<Unit>()
            relayScope.launch {
                alice.outgoingSignals.map { it.signal }.collect { signal ->
                    if (signal.kind == WebRtcSignalKind.OFFER && firstOfferLost.complete(Unit)) return@collect
                    bob.handleSignal(signal)
                }
            }
            relayScope.launch { bob.outgoingSignals.map { it.signal }.collect { alice.handleSignal(it) } }

            val opened = TimeSource.Monotonic.markNow()
            alice.openSession(peerB)
            val failed = withTimeout(ANSWER_TIMEOUT + 10.seconds) {
                alice.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.FAILED }
            }
            assertTrue(opened.elapsedNow() >= ANSWER_TIMEOUT, "failed before the answer timeout")
            assertTrue("unanswered" in failed[peerB]?.reason.orEmpty(), "reason: ${failed[peerB]?.reason}")
            assertFalse(alice.hasSession(peerB))

            val received = withTimeout(30.seconds) {
                coroutineScope {
                    val inbound = async { bob.incomingEnvelopes.first { it.source == peerA } }
                    yield()
                    alice.openSession(peerB)
                    alice.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
                    sendEnvelopeWhenChannelReady(alice, peerB, testEnvelope(peerA, peerB))
                    inbound.await()
                }
            }
            assertEquals(peerA, received.source)
        } finally {
            relayScope.cancel()
            runCatching { alice.stop() }
            runCatching { bob.stop() }
            aliceEngine.close()
            bobEngine.close()
        }
    }

    /**
     * An ICE restart whose offer is lost fails the live session, channels and all: the restart can't recover the
     * connection without its answer. A fresh session then carries envelopes.
     */
    @Test
    fun iceRestartOfferLost_failsTheSession_andAFreshOneCarriesAnEnvelope() = runBlocking {
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))

        val config = MutableStateFlow(WebRtcBackendConfig(answerTimeout = ANSWER_TIMEOUT))
        val network = MutableStateFlow(NetworkState(online = true, generation = 0, change = null))
        val monitor = object : NetworkMonitor {
            override val state: StateFlow<NetworkState> = network
        }
        val aliceEngine = testWebRtcEngine()
        val alice =
            DefaultWebRtcTransport(DefaultWebRtcBackend(config, aliceEngine, monitor, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers))
        val bobEngine = testWebRtcEngine()
        val bob = DefaultWebRtcTransport(
            DefaultWebRtcBackend(config, bobEngine, networkMonitor = null, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers)
        )

        val dropOffers = MutableStateFlow(false)
        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            alice.start(peerA)
            bob.start(peerB)
            relayScope.launch {
                alice.outgoingSignals.map { it.signal }.collect { signal ->
                    if (signal.kind == WebRtcSignalKind.OFFER && dropOffers.value) return@collect
                    bob.handleSignal(signal)
                }
            }
            relayScope.launch { bob.outgoingSignals.map { it.signal }.collect { alice.handleSignal(it) } }

            alice.openSession(peerB)
            withTimeout(30.seconds) {
                alice.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
                bob.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
            }

            dropOffers.value = true
            network.value = NetworkState(online = true, generation = 1, change = NetworkChange.SWITCHED)
            val failed = withTimeout(ANSWER_TIMEOUT + 10.seconds) {
                alice.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.FAILED }
            }
            assertTrue("unanswered" in failed[peerB]?.reason.orEmpty(), "reason: ${failed[peerB]?.reason}")
            // Alice's end closed the connection, so Bob's session goes too.
            withTimeout(60.seconds) {
                bob.sessionStates.first {
                    val phase = it[peerA]?.phase
                    phase == WebRtcSessionPhase.CLOSED || phase == WebRtcSessionPhase.FAILED
                }
            }

            dropOffers.value = false
            val received = withTimeout(30.seconds) {
                coroutineScope {
                    val inbound = async { bob.incomingEnvelopes.first { it.source == peerA } }
                    yield()
                    alice.openSession(peerB)
                    alice.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
                    sendEnvelopeWhenChannelReady(alice, peerB, testEnvelope(peerA, peerB))
                    inbound.await()
                }
            }
            assertEquals(peerA, received.source)
        } finally {
            relayScope.cancel()
            runCatching { alice.stop() }
            runCatching { bob.stop() }
            aliceEngine.close()
            bobEngine.close()
        }
    }

    /**
     * A glare stuck on a dead offer: both sides restart ICE, the impolite side's offer is lost, and it ignores the
     * polite side's, so neither is ever answered. Both sessions fail, and fresh opens from both sides (a glare of
     * new sessions) connect. The offers answered there, and the one rolled back, keep their sessions past the
     * timeout.
     */
    @Test
    fun glareWithBothOffersUnanswered_bothSidesRecover() = runBlocking {
        val peerA = PeerId("a".repeat(64)) // impolite: the smaller id
        val peerB = PeerId("b".repeat(64))

        val config = MutableStateFlow(WebRtcBackendConfig(answerTimeout = ANSWER_TIMEOUT))
        val network = MutableStateFlow(NetworkState(online = true, generation = 0, change = null))
        val monitor = object : NetworkMonitor {
            override val state: StateFlow<NetworkState> = network
        }
        val aliceEngine = testWebRtcEngine()
        val alice =
            DefaultWebRtcTransport(DefaultWebRtcBackend(config, aliceEngine, monitor, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers))
        val bobEngine = testWebRtcEngine()
        val bob =
            DefaultWebRtcTransport(DefaultWebRtcBackend(config, bobEngine, monitor, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers))

        val phase = MutableStateFlow(RelayPhase.PASS)
        val aliceOfferLost = MutableStateFlow(false)
        val freshOffers = MutableStateFlow(0)
        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            alice.start(peerA)
            bob.start(peerB)
            relayScope.launch {
                alice.outgoingSignals.map { it.signal }.collect { signal ->
                    if (signal.kind == WebRtcSignalKind.OFFER) when (phase.value) {
                        RelayPhase.PASS -> Unit
                        RelayPhase.STUCK -> {
                            aliceOfferLost.value = true
                            return@collect
                        }

                        RelayPhase.GLARE -> {
                            freshOffers.update { it + 1 }
                            freshOffers.first { it >= 2 }
                        }
                    }
                    bob.handleSignal(signal)
                }
            }
            relayScope.launch {
                bob.outgoingSignals.map { it.signal }.collect { signal ->
                    if (signal.kind == WebRtcSignalKind.OFFER) when (phase.value) {
                        RelayPhase.PASS -> Unit
                        // Bob's offer arrives only once Alice waits on her own, so she ignores it.
                        RelayPhase.STUCK -> aliceOfferLost.first { it }
                        RelayPhase.GLARE -> {
                            freshOffers.update { it + 1 }
                            freshOffers.first { it >= 2 }
                        }
                    }
                    alice.handleSignal(signal)
                }
            }

            alice.openSession(peerB)
            withTimeout(30.seconds) {
                alice.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
                bob.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
            }

            phase.value = RelayPhase.STUCK
            network.value = NetworkState(online = true, generation = 1, change = NetworkChange.SWITCHED)
            withTimeout(ANSWER_TIMEOUT + 30.seconds) {
                alice.sessionStates.first { it[peerB]?.phase?.isTerminal == true }
                bob.sessionStates.first { it[peerA]?.phase?.isTerminal == true }
            }

            // Each side's fresh offer reaches the other only once both are out: a glare of new sessions.
            phase.value = RelayPhase.GLARE
            withTimeout(30.seconds) {
                coroutineScope {
                    val atBob = async { bob.incomingEnvelopes.first { it.source == peerA } }
                    val atAlice = async { alice.incomingEnvelopes.first { it.source == peerB } }
                    yield()
                    launch { alice.openSession(peerB) }
                    launch { bob.openSession(peerA) }
                    alice.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
                    bob.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
                    sendEnvelopeWhenChannelReady(alice, peerB, testEnvelope(peerA, peerB))
                    sendEnvelopeWhenChannelReady(bob, peerA, testEnvelope(peerB, peerA))
                    atBob.await()
                    atAlice.await()
                }
            }

            delay(ANSWER_TIMEOUT + 2.seconds)
            assertTrue(alice.hasSession(peerB), "an answered offer must not fail its session")
            assertTrue(bob.hasSession(peerA), "a rolled-back offer must not fail its session")
        } finally {
            relayScope.cancel()
            runCatching { alice.stop() }
            runCatching { bob.stop() }
            aliceEngine.close()
            bobEngine.close()
        }
    }

    /**
     * The restart gap's first shape: Bob's process is replaced (a new backend for the same device) while Alice's
     * session with him is up, and Alice's ICE restart reaches the new one. It names Bob's old session, so the new
     * Bob refuses it instead of answering it as a fresh session; Alice's session fails at once, and her next open
     * connects to the new Bob, envelopes going both ways.
     */
    @Test
    fun peerReplacedMidSession_refusesTheOldSessionsIceRestart_andTheNextOpenConnects() = runBlocking {
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))
        val config = MutableStateFlow(WebRtcBackendConfig())
        val network = MutableStateFlow(NetworkState(online = true, generation = 0, change = null))
        val alice = TestPeer(config, monitor(network))
        val oldBob = TestPeer(config)
        val newBob = TestPeer(config)

        val bob = MutableStateFlow(oldBob)
        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            alice.transport.start(peerA)
            oldBob.transport.start(peerB)
            newBob.transport.start(peerB)
            relayScope.launch { alice.signals().collect { bob.value.transport.handleSignal(it) } }
            // A process that is gone sends nothing more.
            relayScope.launch { oldBob.signals().collect { if (bob.value === oldBob) alice.transport.handleSignal(it) } }
            relayScope.launch { newBob.signals().collect { alice.transport.handleSignal(it) } }

            alice.transport.openSession(peerB)
            withTimeout(30.seconds) {
                alice.transport.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
                oldBob.transport.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
            }

            bob.value = newBob
            val restarted = TimeSource.Monotonic.markNow()
            network.value = NetworkState(online = true, generation = 1, change = NetworkChange.SWITCHED)
            val failed = withTimeout(10.seconds) {
                alice.transport.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.FAILED }
            }
            assertTrue("refused" in failed[peerB]?.reason.orEmpty(), "reason: ${failed[peerB]?.reason}")

            // The link keeper re-opens a link that was up past stableLinkAfter at once.
            withTimeout(30.seconds) {
                coroutineScope {
                    val atBob = async { newBob.transport.incomingEnvelopes.first { it.source == peerA } }
                    val atAlice = async { alice.transport.incomingEnvelopes.first { it.source == peerB } }
                    yield()
                    alice.transport.openSession(peerB)
                    alice.transport.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
                    newBob.transport.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
                    sendEnvelopeWhenChannelReady(alice.transport, peerB, testEnvelope(peerA, peerB))
                    sendEnvelopeWhenChannelReady(newBob.transport, peerA, testEnvelope(peerB, peerA))
                    atBob.await()
                    atAlice.await()
                }
            }
            assertTrue(restarted.elapsedNow() < 20.seconds, "recovered in ${restarted.elapsedNow()}")
        } finally {
            relayScope.cancel()
            alice.close()
            oldBob.close()
            newBob.close()
        }
    }

    /**
     * The restart gap's second shape: the replaced Bob offers first, while Alice's ICE restart of the old session
     * is still on its way. Bob's first offer comes from a session newer than the one Alice is paired with, so it
     * replaces hers instead of failing in it; the late ICE restart then reaches the new Bob, which refuses it, and
     * the refusal names a session Alice no longer has. The new link stays up and carries envelopes both ways.
     */
    @Test
    fun replacedPeerOffersFirst_replacesTheOldSession_andTheLateIceRestartChangesNothing(): Unit = runBlocking {
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))
        val config = MutableStateFlow(WebRtcBackendConfig())
        val network = MutableStateFlow(NetworkState(online = true, generation = 0, change = null))
        val alice = TestPeer(config, monitor(network))
        val oldBob = TestPeer(config)
        val newBob = TestPeer(config)

        val bob = MutableStateFlow(oldBob)
        val holdOffers = MutableStateFlow(false)
        val heldOffer = CompletableDeferred<WebRtcSignal>()
        val refusals = MutableStateFlow(0)
        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            alice.transport.start(peerA)
            oldBob.transport.start(peerB)
            newBob.transport.start(peerB)
            relayScope.launch {
                alice.signals().collect { signal ->
                    if (signal.kind == WebRtcSignalKind.OFFER && holdOffers.value && heldOffer.complete(signal)) {
                        return@collect
                    }
                    bob.value.transport.handleSignal(signal)
                }
            }
            relayScope.launch { oldBob.signals().collect { if (bob.value === oldBob) alice.transport.handleSignal(it) } }
            relayScope.launch {
                newBob.signals().collect { signal ->
                    if (signal.kind == WebRtcSignalKind.REFUSAL) refusals.update { it + 1 }
                    alice.transport.handleSignal(signal)
                }
            }

            alice.transport.openSession(peerB)
            withTimeout(30.seconds) {
                alice.transport.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
                oldBob.transport.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
            }

            bob.value = newBob
            holdOffers.value = true
            network.value = NetworkState(online = true, generation = 1, change = NetworkChange.SWITCHED)
            val iceRestart = withTimeout(10.seconds) { heldOffer.await() }

            newBob.transport.openSession(peerA)
            withTimeout(30.seconds) {
                newBob.transport.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
                alice.transport.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
            }
            val connection = alice.transport.sessionStates.value[peerB]?.connection

            newBob.transport.handleSignal(iceRestart)
            withTimeout(10.seconds) { refusals.first { it > 0 } }
            delay(1.seconds)
            assertEquals(WebRtcSessionPhase.CONNECTED, alice.transport.sessionStates.value[peerB]?.phase)
            assertEquals(connection, alice.transport.sessionStates.value[peerB]?.connection)

            withTimeout(30.seconds) {
                coroutineScope {
                    val atBob = async { newBob.transport.incomingEnvelopes.first { it.source == peerA } }
                    val atAlice = async { alice.transport.incomingEnvelopes.first { it.source == peerB } }
                    yield()
                    sendEnvelopeWhenChannelReady(alice.transport, peerB, testEnvelope(peerA, peerB))
                    sendEnvelopeWhenChannelReady(newBob.transport, peerA, testEnvelope(peerB, peerA))
                    atBob.await()
                    atAlice.await()
                }
            }
        } finally {
            relayScope.cancel()
            alice.close()
            oldBob.close()
            newBob.close()
        }
    }

    /**
     * An offer naming a session the receiver doesn't have is refused even while the receiver has another one: the
     * replaced Bob has opened a session of his own (its offer not delivered yet) when Alice's ICE restart of the
     * old one reaches him. Alice's session fails at once, well before the answer timeout, and the new Bob's offer
     * then connects.
     */
    @Test
    fun offerNamingASessionTheReceiverNoLongerHas_isRefusedWhileItHasAnother() = runBlocking {
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))
        val config = MutableStateFlow(WebRtcBackendConfig())
        val network = MutableStateFlow(NetworkState(online = true, generation = 0, change = null))
        val alice = TestPeer(config, monitor(network))
        val oldBob = TestPeer(config)
        val newBob = TestPeer(config)

        val bob = MutableStateFlow(oldBob)
        val newBobsOffer = CompletableDeferred<WebRtcSignal>()
        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            alice.transport.start(peerA)
            oldBob.transport.start(peerB)
            newBob.transport.start(peerB)
            relayScope.launch { alice.signals().collect { bob.value.transport.handleSignal(it) } }
            relayScope.launch { oldBob.signals().collect { if (bob.value === oldBob) alice.transport.handleSignal(it) } }
            relayScope.launch {
                newBob.signals().collect { signal ->
                    if (signal.kind == WebRtcSignalKind.OFFER && newBobsOffer.complete(signal)) return@collect
                    alice.transport.handleSignal(signal)
                }
            }

            alice.transport.openSession(peerB)
            withTimeout(30.seconds) {
                alice.transport.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
                oldBob.transport.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
            }

            bob.value = newBob
            newBob.transport.openSession(peerA)
            val held = withTimeout(10.seconds) { newBobsOffer.await() }
            network.value = NetworkState(online = true, generation = 1, change = NetworkChange.SWITCHED)
            val failed = withTimeout(10.seconds) {
                alice.transport.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.FAILED }
            }
            assertTrue("refused" in failed[peerB]?.reason.orEmpty(), "reason: ${failed[peerB]?.reason}")

            val received = withTimeout(30.seconds) {
                coroutineScope {
                    val inbound = async { alice.transport.incomingEnvelopes.first { it.source == peerB } }
                    yield()
                    alice.transport.handleSignal(held)
                    newBob.transport.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
                    sendEnvelopeWhenChannelReady(newBob.transport, peerA, testEnvelope(peerB, peerA))
                    inbound.await()
                }
            }
            assertEquals(peerB, received.source)
        } finally {
            relayScope.cancel()
            alice.close()
            oldBob.close()
            newBob.close()
        }
    }

    /**
     * A first offer that comes late (it waited in a Tor dial, say) can't tear a live link down: from a session
     * older than the one the receiver is paired with it is ignored, and a copy of the paired session's own first
     * offer is stale. The session stays up, the same connection, and carries an envelope after.
     */
    @Test
    fun lateFirstOffer_fromAnOlderOrThePairedSession_leavesTheLiveSessionUp() = runBlocking {
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))
        val config = MutableStateFlow(WebRtcBackendConfig())
        val alice = TestPeer(config)
        val bob = TestPeer(config)

        val firstOffer = CompletableDeferred<WebRtcSignal>()
        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            alice.transport.start(peerA)
            bob.transport.start(peerB)
            relayScope.launch {
                alice.signals().collect { signal ->
                    if (signal.kind == WebRtcSignalKind.OFFER) firstOffer.complete(signal)
                    bob.transport.handleSignal(signal)
                }
            }
            relayScope.launch { bob.signals().collect { alice.transport.handleSignal(it) } }

            alice.transport.openSession(peerB)
            withTimeout(30.seconds) {
                alice.transport.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
                bob.transport.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
            }
            val connection = bob.transport.sessionStates.value[peerA]?.connection

            val offer = firstOffer.await()
            val older = Uuid.generateV7NonMonotonicAt(Clock.System.now() - 1.minutes)
            bob.transport.handleSignal(offer.copy(sourceSession = WebRtcSessionId(older)))
            bob.transport.handleSignal(offer)
            delay(2.seconds)
            assertEquals(WebRtcSessionPhase.CONNECTED, bob.transport.sessionStates.value[peerA]?.phase)
            assertEquals(connection, bob.transport.sessionStates.value[peerA]?.connection)

            val received = withTimeout(30.seconds) {
                coroutineScope {
                    val inbound = async { bob.transport.incomingEnvelopes.first { it.source == peerA } }
                    yield()
                    sendEnvelopeWhenChannelReady(alice.transport, peerB, testEnvelope(peerA, peerB))
                    inbound.await()
                }
            }
            assertEquals(peerA, received.source)
        } finally {
            relayScope.cancel()
            alice.close()
            bob.close()
        }
    }

    /**
     * A glare of first offers whose impolite offer is lost (the peer was down when it was sent): the impolite side,
     * ignoring the polite one's offer, sends its own again, and the polite side settles the glare on that copy. The
     * link forms in about a round trip, well before the answer timeout that would end it otherwise.
     */
    @Test
    fun glareWithTheImpoliteOfferLost_connectsOnTheOfferSentAgain() = runBlocking {
        val peerA = PeerId("a".repeat(64)) // impolite: the smaller id
        val peerB = PeerId("b".repeat(64))
        val answerTimeout = 20.seconds
        val config = MutableStateFlow(WebRtcBackendConfig(answerTimeout = answerTimeout))
        val alice = TestPeer(config)
        val bob = TestPeer(config)

        val aliceOfferLost = CompletableDeferred<Unit>()
        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            alice.transport.start(peerA)
            bob.transport.start(peerB)
            relayScope.launch {
                alice.signals().collect { signal ->
                    if (signal.kind == WebRtcSignalKind.OFFER && aliceOfferLost.complete(Unit)) return@collect
                    bob.transport.handleSignal(signal)
                }
            }
            relayScope.launch {
                bob.signals().collect { signal ->
                    // Bob's offer reaches Alice only once she waits on her lost one, so she ignores it.
                    if (signal.kind == WebRtcSignalKind.OFFER) aliceOfferLost.await()
                    alice.transport.handleSignal(signal)
                }
            }

            val opened = TimeSource.Monotonic.markNow()
            withTimeout(answerTimeout / 2) {
                coroutineScope {
                    val atBob = async { bob.transport.incomingEnvelopes.first { it.source == peerA } }
                    val atAlice = async { alice.transport.incomingEnvelopes.first { it.source == peerB } }
                    yield()
                    launch { alice.transport.openSession(peerB) }
                    launch { bob.transport.openSession(peerA) }
                    alice.transport.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
                    bob.transport.sessionStates.first { it[peerA]?.phase == WebRtcSessionPhase.CONNECTED }
                    sendEnvelopeWhenChannelReady(alice.transport, peerB, testEnvelope(peerA, peerB))
                    sendEnvelopeWhenChannelReady(bob.transport, peerA, testEnvelope(peerB, peerA))
                    atBob.await()
                    atAlice.await()
                }
            }
            assertTrue(opened.elapsedNow() < answerTimeout, "connected after ${opened.elapsedNow()}")
        } finally {
            relayScope.cancel()
            alice.close()
            bob.close()
        }
    }

    /**
     * The router sends a signal only while its session is the live one (a signal can wait behind a slow Tor dial):
     * a connected session's signals are current, they stop being so once it is closed, the next session's are,
     * and a refusal always is.
     */
    @Test
    fun signalsOfAnEndedSession_areNoLongerCurrent_butARefusalAlwaysIs() = runBlocking {
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))
        val config = MutableStateFlow(WebRtcBackendConfig())
        val alice = TestPeer(config)
        val bob = TestPeer(config)
        val aliceOffers = Channel<WebRtcSignal>(Channel.UNLIMITED)
        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            alice.transport.start(peerA)
            bob.transport.start(peerB)
            relayScope.launch {
                alice.signals().collect { signal ->
                    if (signal.kind == WebRtcSignalKind.OFFER) aliceOffers.send(signal)
                    bob.transport.handleSignal(signal)
                }
            }
            relayScope.launch { bob.signals().collect { alice.transport.handleSignal(it) } }

            alice.transport.openSession(peerB)
            val first = withTimeout(10.seconds) { aliceOffers.receive() }
            withTimeout(30.seconds) {
                alice.transport.sessionStates.first { it[peerB]?.phase == WebRtcSessionPhase.CONNECTED }
            }
            assertTrue(alice.transport.isCurrent(first))

            alice.transport.closeSession(peerB)
            assertFalse(alice.transport.isCurrent(first))
            val refusal = WebRtcSignal(
                WebRtcSignalKind.REFUSAL, peerA, peerB, WebRtcSessionId.next(), first.sourceSession, ByteArray(0),
            )
            assertTrue(alice.transport.isCurrent(refusal))

            alice.transport.openSession(peerB)
            val next = withTimeout(10.seconds) { aliceOffers.receive() }
            assertNotEquals(first.sourceSession, next.sourceSession)
            assertTrue(alice.transport.isCurrent(next))
            assertFalse(alice.transport.isCurrent(first))
        } finally {
            relayScope.cancel()
            alice.close()
            bob.close()
        }
    }

    /** One peer's stack for the session-id tests: its transport over a backend on an engine of its own. */
    private class TestPeer(config: StateFlow<WebRtcBackendConfig>, monitor: NetworkMonitor? = null) {
        val engine = testWebRtcEngine()
        val transport = DefaultWebRtcTransport(
            DefaultWebRtcBackend(config, engine, networkMonitor = monitor, mediaTracks = NoopMediaTracks, iceServerSource = NoOfferedIceServers)
        )

        fun signals() = transport.outgoingSignals.map { it.signal }

        suspend fun close() {
            runCatching { transport.stop() }
            engine.close()
        }
    }

    private fun monitor(network: StateFlow<NetworkState>) = object : NetworkMonitor {
        override val state: StateFlow<NetworkState> = network
    }

    private fun iceUfrag(sdp: String): String? =
        sdp.lineSequence().firstOrNull { it.startsWith("a=ice-ufrag:") }?.substringAfter(':')?.trim()

    private fun testEnvelope(source: PeerId, target: PeerId): BinaryEnvelope {
        val t0 = epochSeconds(1_800_000_000L)
        return BinaryEnvelope(
            packetId = Uuid.random(),
            packetType = PacketType.MESSAGE,
            dispositionRequested = true,
            createdAt = t0,
            expiresAt = t0 + 1.hours,
            source = source,
            target = target,
            routingHeader = MessageHeader(origin = source, finalTarget = target).encode(),
            content = byteArrayOf(0x01),
            signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
        )
    }

    /**
     * CONNECTED now means the envelope channel is open for send (the transport only
     * reports it on channel OPEN), so the first send normally succeeds immediately.
     * The retry loop is retained as a safety net against residual native races.
     */
    private suspend fun sendEnvelopeWhenChannelReady(
        transport: DefaultWebRtcTransport,
        target: PeerId,
        envelope: BinaryEnvelope,
    ) {
        withTimeout(90_000L.milliseconds) {
            var last: Exception? = null
            repeat(300) {
                try {
                    transport.sendEnvelope(target, envelope)
                    return@withTimeout
                } catch (e: IllegalStateException) {
                    last = e
                    delay(100L.milliseconds)
                }
            }
            throw AssertionError("Timed out waiting for data channel to open", last)
        }
    }

    private enum class RelayPhase { PASS, STUCK, GLARE }

    private companion object {
        val ANSWER_TIMEOUT = 3.seconds
    }
}
