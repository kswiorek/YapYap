package org.yapyap.transport.webrtc

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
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
import org.yapyap.protocol.envelopes.MessageHeader
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.protocol.envelopes.WebRtcSignalKind
import org.yapyap.testfixtures.NoopMediaTracks
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.testWebRtcEngine
import org.yapyap.transport.TransportException
import org.yapyap.transport.network.NetworkChange
import org.yapyap.transport.network.NetworkMonitor
import org.yapyap.transport.network.NetworkState
import org.yapyap.transport.webrtc.backend.DefaultWebRtcBackend
import org.yapyap.transport.webrtc.backend.WebRtcBackendConfig
import org.yapyap.transport.webrtc.transport.DefaultWebRtcTransport
import org.yapyap.transport.webrtc.types.OutgoingWebRtcSignal
import org.yapyap.transport.webrtc.types.WebRtcFileChannelEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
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
        val backendA = DefaultWebRtcBackend(config, engineA, networkMonitor = null, mediaTracks = NoopMediaTracks)
        val engineB = testWebRtcEngine()
        val backendB = DefaultWebRtcBackend(config, engineB, networkMonitor = null, mediaTracks = NoopMediaTracks)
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
        val backendA = DefaultWebRtcBackend(config, engineA, networkMonitor = null, mediaTracks = NoopMediaTracks)
        val engineB = testWebRtcEngine()
        val backendB = DefaultWebRtcBackend(config, engineB, networkMonitor = null, mediaTracks = NoopMediaTracks)
        val alice = DefaultWebRtcTransport(backendA)
        val bob = DefaultWebRtcTransport(backendB)

        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val relayJobs = mutableListOf<Job>()

        val routingHeader = MessageHeader(origin = peerA, finalTarget = peerB).encode()
        val payload =
            ByteArray(size = WebRtcBackendConfig().maxPayloadBytes - BinaryEnvelope.ENCODED_OVERHEAD_BYTES - routingHeader.size) { (it % 251).toByte() }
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
        val backendA = DefaultWebRtcBackend(config, engineA, networkMonitor = null, mediaTracks = NoopMediaTracks)
        val engineB = testWebRtcEngine()
        val backendB = DefaultWebRtcBackend(config, engineB, networkMonitor = null, mediaTracks = NoopMediaTracks)
        val alice = DefaultWebRtcTransport(backendA)
        val bob = DefaultWebRtcTransport(backendB)

        val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val relayJobs = mutableListOf<Job>()

        // Payload alone hits the limit, so the encoded envelope exceeds it.
        val payload = ByteArray(size = WebRtcBackendConfig().maxPayloadBytes) { (it % 251).toByte() }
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
            assertEquals(WebRtcBackendConfig().maxPayloadBytes, failure.limitBytes)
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
        val backendA = DefaultWebRtcBackend(config, engineA, networkMonitor = null, mediaTracks = NoopMediaTracks)
        val engineB = testWebRtcEngine()
        val backendB = DefaultWebRtcBackend(config, engineB, networkMonitor = null, mediaTracks = NoopMediaTracks)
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
                mediaTracks = NoopMediaTracks
            )
        )
        val bobEngine = testWebRtcEngine()
        val bob = DefaultWebRtcTransport(
            DefaultWebRtcBackend(
                config,
                bobEngine,
                networkMonitor = null,
                mediaTracks = NoopMediaTracks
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
            DefaultWebRtcTransport(DefaultWebRtcBackend(config, aliceEngine, monitor, mediaTracks = NoopMediaTracks))
        val bobEngine = testWebRtcEngine()
        val bob = DefaultWebRtcTransport(
            DefaultWebRtcBackend(
                config,
                bobEngine,
                networkMonitor = null,
                mediaTracks = NoopMediaTracks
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
                mediaTracks = NoopMediaTracks
            )
        )
        val bobEngine = testWebRtcEngine()
        val bob = DefaultWebRtcTransport(
            DefaultWebRtcBackend(
                config,
                bobEngine,
                networkMonitor = null,
                mediaTracks = NoopMediaTracks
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
                mediaTracks = NoopMediaTracks
            )
        )
        val bobEngine = testWebRtcEngine()
        val bob = DefaultWebRtcTransport(
            DefaultWebRtcBackend(
                config,
                bobEngine,
                networkMonitor = null,
                mediaTracks = NoopMediaTracks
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

                        WebRtcSignalKind.ANSWER -> bob.handleSignal(signal)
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
}
