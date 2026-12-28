package org.yapyap.transport.webrtc

import org.yapyap.transport.webrtc.backend.WEBRTC_MAX_PAYLOAD_BYTES
import io.ktor.client.webrtc.WebRtc
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.WebRtcSessionId
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.protocol.envelopes.WebRtcSignalKind
import org.yapyap.testfixtures.NoOfferedIceServers
import org.yapyap.testfixtures.NoopMediaTracks
import org.yapyap.testfixtures.testWebRtcEngine
import org.yapyap.transport.TransportException
import org.yapyap.transport.testEnvelope
import org.yapyap.transport.webrtc.transport.WebRtcIncomingEnvelope
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import kotlinx.coroutines.CoroutineStart
import kotlin.time.Duration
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
    fun defaultWebRtcTransport_twoPeers_relayBootstrapSignals_andDeliverEnvelope() = peersTest {
        val (alice, bob) = pair()
        alice.transport.openSession(bob.id)
        awaitConnected(alice, bob)

        val (sent, received) = deliver(alice, bob, byteArrayOf(0x01, 0x02, 0x03, 0x04))

        assertEquals(alice.id, received.source)
        assertEquals(sent.packetId, received.envelope.packetId)
        assertEquals(sent.packetType, received.envelope.packetType)
        assertContentEquals(sent.content, received.envelope.content)
    }

    /** The native side refuses a TURN server without credentials, and with it every other server of the list. */
    @Test
    fun openSession_offeredServerTheNativeSideRefuses_stillOffersWithTheConfiguredOnes() = peersTest {
        val refused = listOf(WebRtcIceServerConfig(listOf("turn:relay.example:3478")))
        val alice = peer(peerA, iceServers = IceServerSource { refused })

        assertFails {
            alice.engine.createPeerConnection {
                iceServers = refused.map { WebRtc.IceServer(it.urls, it.username, it.password) }
            }
        }
        withTimeout(20.seconds) {
            coroutineScope {
                val offer = async(start = CoroutineStart.UNDISPATCHED) {
                    alice.transport.outgoingSignals.first { it.signal.kind == WebRtcSignalKind.OFFER }
                }
                alice.transport.openSession(peerB)
                offer.await()
            }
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
    fun defaultWebRtcTransport_twoPeers_deliversMaxSize() = peersTest {
        val (alice, bob) = pair()
        alice.transport.openSession(bob.id)
        awaitConnected(alice, bob)

        val overhead = testEnvelope(ByteArray(0), alice.id, bob.id).encode().size
        val content = ByteArray(WEBRTC_MAX_PAYLOAD_BYTES - overhead) { (it % 251).toByte() }
        val (sent, received) = deliver(alice, bob, content)

        assertEquals(sent.packetId, received.envelope.packetId)
        assertEquals(sent.packetType, received.envelope.packetType)
        assertContentEquals(sent.content, received.envelope.content)
    }

    /**
     * Envelopes over the configured limit fail fast with [TransportException.PayloadTooLarge]
     * instead of being silently lost on the wire.
     */
    @Test
    fun defaultWebRtcTransport_twoPeers_rejectsOversizeEnvelopeFast() = peersTest {
        val (alice, bob) = pair()
        alice.transport.openSession(bob.id)
        awaitConnected(alice, bob)
        // The content alone hits the limit, so the encoded envelope exceeds it.
        val out = testEnvelope(ByteArray(WEBRTC_MAX_PAYLOAD_BYTES), alice.id, bob.id)

        val failure = assertFailsWith<TransportException.PayloadTooLarge> {
            withTimeout(15.seconds) { alice.transport.sendEnvelope(bob.id, out) }
        }

        // The limit applies to the on-wire message (encoded envelope), not the payload.
        assertEquals(out.encode().size, failure.sizeBytes)
        assertEquals(WEBRTC_MAX_PAYLOAD_BYTES, failure.limitBytes)
    }

    /**
     * The previously-silent transition: when one side tears its session down, the remote
     * side must observe a terminal state instead of sticking at CONNECTED forever. The
     * local close is orderly (deterministic CLOSED); the remote side gets no signal at
     * all, so whatever it observes arrives purely through channel/connection observers —
     * accept either terminal phase, since native stacks may report CLOSED or FAILED first.
     */
    @Test
    fun remoteClose_surfacesTerminalState() = peersTest {
        val (alice, bob) = pair()
        alice.transport.openSession(bob.id)
        awaitConnected(alice, bob)

        alice.transport.closeSession(bob.id)

        withTimeout(60.seconds) {
            alice.transport.sessionStates.first { it[bob.id]?.phase == WebRtcSessionPhase.CLOSED }
        }
        awaitEnded(bob, alice)
    }

    /**
     * A file channel opened by one side is adopted by the other (it must look reliable there), carries
     * frames both ways in order, and a remote close reports Removed only after the last frame arrived.
     */
    @Test
    fun fileChannel_carriesFramesBothWays_andRemovedFollowsTheLastFrame() = peersTest {
        val (alice, bob) = pair()
        alice.transport.openSession(bob.id)
        awaitConnected(alice, bob)
        val frameCount = 50

        withTimeout(30.seconds) {
            coroutineScope {
                val bobActive = async(start = CoroutineStart.UNDISPATCHED) {
                    bob.transport.fileChannelEvents.first { it is WebRtcFileChannelEvent.Active }.channel
                }
                val bobFrames = async(start = CoroutineStart.UNDISPATCHED) {
                    bob.transport.incomingFileFrames.take(frameCount).toList()
                }
                val bobRemoved = async(start = CoroutineStart.UNDISPATCHED) {
                    bob.transport.fileChannelEvents.first { it is WebRtcFileChannelEvent.Removed }.channel
                }

                val channel = alice.transport.openFileChannel(bob.id)
                repeat(frameCount) { i -> alice.transport.sendFileFrame(channel, byteArrayOf(i.toByte())) }

                val inbound = bobActive.await()
                assertEquals(channel.label, inbound.label)
                assertEquals(alice.id, inbound.peer)
                assertEquals((0 until frameCount).map { it.toByte() }, bobFrames.await().map { it.payload.single() })

                // And back, on the channel bob adopted.
                val reply = async(start = CoroutineStart.UNDISPATCHED) { alice.transport.incomingFileFrames.first() }
                bob.transport.sendFileFrame(inbound, byteArrayOf(0x7f))
                assertEquals(channel, reply.await().channel)

                alice.transport.closeFileChannel(channel)
                assertEquals(inbound, bobRemoved.await())
            }
        }
    }

    /**
     * A network change restarts ICE on the live session (a fresh ufrag in a new offer) instead of tearing it
     * down: the session never leaves CONNECTED and a file channel opened before carries frames after.
     */
    @Test
    fun networkSwitch_restartsIce_andKeepsTheSessionAndItsChannels() = peersTest {
        val network = SwitchableNetwork()
        val alice = peer(peerA, monitor = network)
        val bob = peer(peerB)
        val aliceOffers = MutableStateFlow<List<OutgoingWebRtcSignal>>(emptyList())
        val bobAnswers = MutableStateFlow<List<OutgoingWebRtcSignal>>(emptyList())
        background.launch {
            alice.transport.outgoingSignals.collect { outgoing ->
                if (outgoing.signal.kind == WebRtcSignalKind.OFFER) aliceOffers.update { it + outgoing }
                bob.transport.handleSignal(outgoing.signal)
            }
        }
        background.launch {
            bob.transport.outgoingSignals.collect { outgoing ->
                alice.transport.handleSignal(outgoing.signal)
                if (outgoing.signal.kind == WebRtcSignalKind.ANSWER) bobAnswers.update { it + outgoing }
            }
        }
        alice.transport.openSession(bob.id)
        awaitConnected(alice, bob)
        val aliceLeftConnected = MutableStateFlow(false)
        background.launch {
            alice.transport.sessionStates.collect {
                if (it[bob.id]?.phase != WebRtcSessionPhase.CONNECTED) aliceLeftConnected.value = true
            }
        }

        withTimeout(30.seconds) {
            coroutineScope {
                val frames = async(start = CoroutineStart.UNDISPATCHED) { bob.transport.incomingFileFrames.take(2).toList() }
                val channel = alice.transport.openFileChannel(bob.id)
                alice.transport.sendFileFrame(channel, byteArrayOf(1))

                val offersBefore = aliceOffers.value.size
                val answersBefore = bobAnswers.value.size
                network.switch()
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

                alice.transport.sendFileFrame(channel, byteArrayOf(2))
                assertEquals(listOf<Byte>(1, 2), frames.await().map { it.payload.single() })
            }
        }
        assertTrue(alice.transport.hasSession(bob.id))
        assertEquals(false, aliceLeftConnected.value, "an ICE restart must not report the session as down")
    }

    /**
     * A session the remote closed is forgotten, not kept as a dead entry: opening it again builds a fresh
     * connection that carries envelopes.
     */
    @Test
    fun remotelyClosedSession_reopensAsAFreshConnection() = peersTest {
        val (alice, bob) = pair()
        alice.transport.openSession(bob.id)
        awaitConnected(alice, bob)
        alice.transport.closeSession(bob.id)
        awaitEnded(bob, alice)

        bob.transport.openSession(alice.id)
        awaitConnected(bob, alice)

        assertEquals(bob.id, deliver(bob, alice).second.source)
    }

    /**
     * ICE candidates that overtake their offer (e.g. on another Tor stream) are kept for the session the offer
     * creates. Bob's own candidates are dropped and Alice's offer is held back until after hers, so the
     * connection can only form if Bob kept the candidates that came first.
     */
    @Test
    fun iceCandidatesBeforeTheOffer_areKeptForTheSessionItCreates() = peersTest {
        val alice = peer(peerA)
        val bob = peer(peerB)
        val heldOffer = CompletableDeferred<WebRtcSignal>()
        val forwardedIce = MutableStateFlow(0)
        relay(alice) { signal ->
            if (signal.kind == WebRtcSignalKind.OFFER && heldOffer.complete(signal)) return@relay
            bob.transport.handleSignal(signal)
            if (signal.kind == WebRtcSignalKind.ICE) forwardedIce.update { it + 1 }
        }
        relay(bob) { signal -> if (signal.kind != WebRtcSignalKind.ICE) alice.transport.handleSignal(signal) }

        alice.transport.openSession(bob.id)
        val offer = withTimeout(30.seconds) {
            forwardedIce.first { it > 0 }
            heldOffer.await()
        }
        delay(500.milliseconds) // let the rest of Alice's candidates overtake the offer too
        bob.transport.handleSignal(offer)
        awaitConnected(alice, bob)
    }

    /**
     * A first offer lost on the way (sent into a dead Tor link, say) is never answered: the session fails once
     * [WebRtcBackendConfig.answerTimeout] has passed, instead of holding the peer's slot, and the next open builds a
     * fresh session that connects.
     */
    @Test
    fun firstOfferLost_failsTheSessionAfterTheAnswerTimeout_andTheNextOpenConnects() = peersTest {
        val config = WebRtcBackendConfig(answerTimeout = ANSWER_TIMEOUT)
        val alice = peer(peerA, config)
        val bob = peer(peerB, config)
        val firstOfferLost = CompletableDeferred<Unit>()
        relay(alice) { signal ->
            if (signal.kind == WebRtcSignalKind.OFFER && firstOfferLost.complete(Unit)) return@relay
            bob.transport.handleSignal(signal)
        }
        relay(bob) { alice.transport.handleSignal(it) }

        val opened = TimeSource.Monotonic.markNow()
        alice.transport.openSession(bob.id)
        val failed = awaitFailed(alice, bob, ANSWER_TIMEOUT + 10.seconds)
        assertTrue(opened.elapsedNow() >= ANSWER_TIMEOUT, "failed before the answer timeout")
        assertTrue("unanswered" in failed.reason.orEmpty(), "reason: ${failed.reason}")
        assertFalse(alice.transport.hasSession(bob.id))

        alice.transport.openSession(bob.id)
        awaitConnected(alice, bob)
        assertEquals(alice.id, deliver(alice, bob).second.source)
    }

    /**
     * An ICE restart whose offer is lost fails the live session, channels and all: the restart can't recover the
     * connection without its answer. A fresh session then carries envelopes.
     */
    @Test
    fun iceRestartOfferLost_failsTheSession_andAFreshOneCarriesAnEnvelope() = peersTest {
        val config = WebRtcBackendConfig(answerTimeout = ANSWER_TIMEOUT)
        val network = SwitchableNetwork()
        val alice = peer(peerA, config, monitor = network)
        val bob = peer(peerB, config)
        val dropOffers = MutableStateFlow(false)
        relay(alice) { signal ->
            if (signal.kind == WebRtcSignalKind.OFFER && dropOffers.value) return@relay
            bob.transport.handleSignal(signal)
        }
        relay(bob) { alice.transport.handleSignal(it) }
        alice.transport.openSession(bob.id)
        awaitConnected(alice, bob)

        dropOffers.value = true
        network.switch()
        val failed = awaitFailed(alice, bob, ANSWER_TIMEOUT + 10.seconds)
        assertTrue("unanswered" in failed.reason.orEmpty(), "reason: ${failed.reason}")
        // Alice's end closed the connection, so Bob's session goes too.
        awaitEnded(bob, alice)

        dropOffers.value = false
        alice.transport.openSession(bob.id)
        awaitConnected(alice, bob)
        assertEquals(alice.id, deliver(alice, bob).second.source)
    }

    /**
     * A glare stuck on a dead offer: both sides restart ICE, the impolite side's offer is lost, and it ignores the
     * polite side's, so neither is ever answered. Both sessions fail, and fresh opens from both sides (a glare of
     * new sessions) connect. The offers answered there, and the one rolled back, keep their sessions past the
     * timeout.
     */
    @Test
    fun glareWithBothOffersUnanswered_bothSidesRecover() = peersTest {
        val config = WebRtcBackendConfig(answerTimeout = ANSWER_TIMEOUT)
        val network = SwitchableNetwork()
        val alice = peer(peerA, config, monitor = network) // impolite: the smaller id
        val bob = peer(peerB, config, monitor = network)
        val phase = MutableStateFlow(RelayPhase.PASS)
        val aliceOfferLost = MutableStateFlow(false)
        val freshOffers = MutableStateFlow(0)
        suspend fun awaitBothFreshOffers() {
            freshOffers.update { it + 1 }
            freshOffers.first { it >= 2 }
        }
        relay(alice) { signal ->
            if (signal.kind == WebRtcSignalKind.OFFER) when (phase.value) {
                RelayPhase.PASS -> Unit
                RelayPhase.STUCK -> {
                    aliceOfferLost.value = true
                    return@relay
                }

                RelayPhase.GLARE -> awaitBothFreshOffers()
            }
            bob.transport.handleSignal(signal)
        }
        relay(bob) { signal ->
            if (signal.kind == WebRtcSignalKind.OFFER) when (phase.value) {
                RelayPhase.PASS -> Unit
                // Bob's offer arrives only once Alice waits on her own, so she ignores it.
                RelayPhase.STUCK -> aliceOfferLost.first { it }
                RelayPhase.GLARE -> awaitBothFreshOffers()
            }
            alice.transport.handleSignal(signal)
        }
        alice.transport.openSession(bob.id)
        awaitConnected(alice, bob)

        phase.value = RelayPhase.STUCK
        network.switch()
        withTimeout(ANSWER_TIMEOUT + 30.seconds) {
            alice.transport.sessionStates.first { it[bob.id]?.phase?.isTerminal == true }
            bob.transport.sessionStates.first { it[alice.id]?.phase?.isTerminal == true }
        }

        // Each side's fresh offer reaches the other only once both are out: a glare of new sessions.
        phase.value = RelayPhase.GLARE
        exchange(alice, bob) {
            launch { alice.transport.openSession(bob.id) }
            launch { bob.transport.openSession(alice.id) }
        }

        delay(ANSWER_TIMEOUT + 2.seconds)
        assertTrue(alice.transport.hasSession(bob.id), "an answered offer must not fail its session")
        assertTrue(bob.transport.hasSession(alice.id), "a rolled-back offer must not fail its session")
    }

    /**
     * The restart gap's first shape: Bob's process is replaced (a new backend for the same device) while Alice's
     * session with him is up, and Alice's ICE restart reaches the new one. It names Bob's old session, so the new
     * Bob refuses it instead of answering it as a fresh session; Alice's session fails at once, and her next open
     * connects to the new Bob, envelopes going both ways.
     */
    @Test
    fun peerReplacedMidSession_refusesTheOldSessionsIceRestart_andTheNextOpenConnects() = peersTest {
        val network = SwitchableNetwork()
        val alice = peer(peerA, monitor = network)
        val oldBob = peer(peerB)
        val newBob = peer(peerB)
        val bob = MutableStateFlow(oldBob)
        relay(alice) { bob.value.transport.handleSignal(it) }
        // A process that is gone sends nothing more.
        relay(oldBob) { if (bob.value === oldBob) alice.transport.handleSignal(it) }
        relay(newBob) { alice.transport.handleSignal(it) }
        alice.transport.openSession(oldBob.id)
        awaitConnected(alice, oldBob)

        bob.value = newBob
        val restarted = TimeSource.Monotonic.markNow()
        network.switch()
        val failed = awaitFailed(alice, newBob, 10.seconds)
        assertTrue("refused" in failed.reason.orEmpty(), "reason: ${failed.reason}")

        // The link keeper re-opens a link that was up past stableLinkAfter at once.
        exchange(alice, newBob) { launch { alice.transport.openSession(newBob.id) } }
        assertTrue(restarted.elapsedNow() < 20.seconds, "recovered in ${restarted.elapsedNow()}")
    }

    /**
     * The restart gap's second shape: the replaced Bob offers first, while Alice's ICE restart of the old session
     * is still on its way. Bob's first offer comes from a session newer than the one Alice is paired with, so it
     * replaces hers instead of failing in it; the late ICE restart then reaches the new Bob, which refuses it, and
     * the refusal names a session Alice no longer has. The new link stays up and carries envelopes both ways.
     */
    @Test
    fun replacedPeerOffersFirst_replacesTheOldSession_andTheLateIceRestartChangesNothing() = peersTest {
        val network = SwitchableNetwork()
        val alice = peer(peerA, monitor = network)
        val oldBob = peer(peerB)
        val newBob = peer(peerB)
        val bob = MutableStateFlow(oldBob)
        val holdOffers = MutableStateFlow(false)
        val heldOffer = CompletableDeferred<WebRtcSignal>()
        val refusals = MutableStateFlow(0)
        relay(alice) { signal ->
            if (signal.kind == WebRtcSignalKind.OFFER && holdOffers.value && heldOffer.complete(signal)) return@relay
            bob.value.transport.handleSignal(signal)
        }
        relay(oldBob) { if (bob.value === oldBob) alice.transport.handleSignal(it) }
        relay(newBob) { signal ->
            if (signal.kind == WebRtcSignalKind.REFUSAL) refusals.update { it + 1 }
            alice.transport.handleSignal(signal)
        }
        alice.transport.openSession(oldBob.id)
        awaitConnected(alice, oldBob)

        bob.value = newBob
        holdOffers.value = true
        network.switch()
        val iceRestart = withTimeout(10.seconds) { heldOffer.await() }

        newBob.transport.openSession(alice.id)
        awaitConnected(newBob, alice)
        val connection = alice.transport.sessionStates.value[newBob.id]?.connection

        newBob.transport.handleSignal(iceRestart)
        withTimeout(10.seconds) { refusals.first { it > 0 } }
        delay(1.seconds)
        assertEquals(WebRtcSessionPhase.CONNECTED, alice.transport.sessionStates.value[newBob.id]?.phase)
        assertEquals(connection, alice.transport.sessionStates.value[newBob.id]?.connection)

        exchange(alice, newBob)
    }

    /**
     * An offer naming a session the receiver doesn't have is refused even while the receiver has another one: the
     * replaced Bob has opened a session of his own (its offer not delivered yet) when Alice's ICE restart of the
     * old one reaches him. Alice's session fails at once, well before the answer timeout, and the new Bob's offer
     * then connects.
     */
    @Test
    fun offerNamingASessionTheReceiverNoLongerHas_isRefusedWhileItHasAnother() = peersTest {
        val network = SwitchableNetwork()
        val alice = peer(peerA, monitor = network)
        val oldBob = peer(peerB)
        val newBob = peer(peerB)
        val bob = MutableStateFlow(oldBob)
        val newBobsOffer = CompletableDeferred<WebRtcSignal>()
        relay(alice) { bob.value.transport.handleSignal(it) }
        relay(oldBob) { if (bob.value === oldBob) alice.transport.handleSignal(it) }
        relay(newBob) { signal ->
            if (signal.kind == WebRtcSignalKind.OFFER && newBobsOffer.complete(signal)) return@relay
            alice.transport.handleSignal(signal)
        }
        alice.transport.openSession(oldBob.id)
        awaitConnected(alice, oldBob)

        bob.value = newBob
        newBob.transport.openSession(alice.id)
        val held = withTimeout(10.seconds) { newBobsOffer.await() }
        network.switch()
        val failed = awaitFailed(alice, newBob, 10.seconds)
        assertTrue("refused" in failed.reason.orEmpty(), "reason: ${failed.reason}")

        alice.transport.handleSignal(held)
        awaitConnected(newBob, alice)
        assertEquals(newBob.id, deliver(newBob, alice).second.source)
    }

    /**
     * A first offer that comes late (it waited in a Tor dial, say) can't tear a live link down: from a session
     * older than the one the receiver is paired with it is ignored, and a copy of the paired session's own first
     * offer is stale. The session stays up, the same connection, and carries an envelope after.
     */
    @Test
    fun lateFirstOffer_fromAnOlderOrThePairedSession_leavesTheLiveSessionUp() = peersTest {
        val alice = peer(peerA)
        val bob = peer(peerB)
        val firstOffer = CompletableDeferred<WebRtcSignal>()
        relay(alice) { signal ->
            if (signal.kind == WebRtcSignalKind.OFFER) firstOffer.complete(signal)
            bob.transport.handleSignal(signal)
        }
        relay(bob) { alice.transport.handleSignal(it) }
        alice.transport.openSession(bob.id)
        awaitConnected(alice, bob)
        val connection = bob.transport.sessionStates.value[alice.id]?.connection

        val offer = firstOffer.await()
        val older = Uuid.generateV7NonMonotonicAt(Clock.System.now() - 1.minutes)
        bob.transport.handleSignal(offer.copy(sourceSession = WebRtcSessionId(older)))
        bob.transport.handleSignal(offer)
        delay(2.seconds)
        assertEquals(WebRtcSessionPhase.CONNECTED, bob.transport.sessionStates.value[alice.id]?.phase)
        assertEquals(connection, bob.transport.sessionStates.value[alice.id]?.connection)

        assertEquals(alice.id, deliver(alice, bob).second.source)
    }

    /**
     * A glare of first offers whose impolite offer is lost (the peer was down when it was sent): the impolite side,
     * ignoring the polite one's offer, sends its own again, and the polite side settles the glare on that copy. The
     * link forms in about a round trip, well before the answer timeout that would end it otherwise.
     */
    @Test
    fun glareWithTheImpoliteOfferLost_connectsOnTheOfferSentAgain() = peersTest {
        val answerTimeout = 20.seconds
        val config = WebRtcBackendConfig(answerTimeout = answerTimeout)
        val alice = peer(peerA, config) // impolite: the smaller id
        val bob = peer(peerB, config)
        val aliceOfferLost = CompletableDeferred<Unit>()
        relay(alice) { signal ->
            if (signal.kind == WebRtcSignalKind.OFFER && aliceOfferLost.complete(Unit)) return@relay
            bob.transport.handleSignal(signal)
        }
        relay(bob) { signal ->
            // Bob's offer reaches Alice only once she waits on her lost one, so she ignores it.
            if (signal.kind == WebRtcSignalKind.OFFER) aliceOfferLost.await()
            alice.transport.handleSignal(signal)
        }

        val opened = TimeSource.Monotonic.markNow()
        withTimeout(answerTimeout / 2) {
            exchange(alice, bob) {
                launch { alice.transport.openSession(bob.id) }
                launch { bob.transport.openSession(alice.id) }
            }
        }
        assertTrue(opened.elapsedNow() < answerTimeout, "connected after ${opened.elapsedNow()}")
    }

    /**
     * The router sends a signal only while its session is the live one (a signal can wait behind a slow Tor dial):
     * a connected session's signals are current, they stop being so once it is closed, the next session's are,
     * and a refusal always is.
     */
    @Test
    fun signalsOfAnEndedSession_areNoLongerCurrent_butARefusalAlwaysIs() = peersTest {
        val alice = peer(peerA)
        val bob = peer(peerB)
        val aliceOffers = Channel<WebRtcSignal>(Channel.UNLIMITED)
        relay(alice) { signal ->
            if (signal.kind == WebRtcSignalKind.OFFER) aliceOffers.send(signal)
            bob.transport.handleSignal(signal)
        }
        relay(bob) { alice.transport.handleSignal(it) }

        alice.transport.openSession(bob.id)
        val first = withTimeout(10.seconds) { aliceOffers.receive() }
        awaitConnected(alice, bob)
        assertTrue(alice.transport.isCurrent(first))

        alice.transport.closeSession(bob.id)
        assertFalse(alice.transport.isCurrent(first))
        val refusal = WebRtcSignal(
            WebRtcSignalKind.REFUSAL, alice.id, bob.id, WebRtcSessionId.next(), first.sourceSession, ByteArray(0),
        )
        assertTrue(alice.transport.isCurrent(refusal))

        alice.transport.openSession(bob.id)
        val next = withTimeout(10.seconds) { aliceOffers.receive() }
        assertNotEquals(first.sourceSession, next.sourceSession)
        assertTrue(alice.transport.isCurrent(next))
        assertFalse(alice.transport.isCurrent(first))
    }

    /** One peer's stack: its transport over a backend on an engine of its own. */
    private class TestPeer(val id: PeerId, config: WebRtcBackendConfig, monitor: NetworkMonitor?, iceServers: IceServerSource) {
        val engine = testWebRtcEngine()
        val transport = DefaultWebRtcTransport(
            DefaultWebRtcBackend(
                MutableStateFlow(config),
                engine,
                networkMonitor = monitor,
                mediaTracks = NoopMediaTracks,
                iceServerSource = iceServers,
            ),
        )

        suspend fun close() {
            runCatching { transport.stop() }
            engine.close()
        }
    }

    private class SwitchableNetwork : NetworkMonitor {
        override val state = MutableStateFlow(NetworkState(online = true, generation = 0, change = null))

        fun switch() {
            state.value = NetworkState(online = true, generation = state.value.generation + 1, change = NetworkChange.SWITCHED)
        }
    }

    /** The peers of one test and the coroutines that carry signals between them, closed when it ends. */
    private class Peers {
        val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val peers = mutableListOf<TestPeer>()

        /** A started peer. */
        suspend fun peer(
            id: PeerId,
            config: WebRtcBackendConfig = WebRtcBackendConfig(),
            monitor: NetworkMonitor? = null,
            iceServers: IceServerSource = NoOfferedIceServers,
        ): TestPeer = TestPeer(id, config, monitor, iceServers).also {
            peers += it
            it.transport.start(id)
        }

        /** Hands every signal [from] sends to [deliver], one at a time. */
        fun relay(from: TestPeer, deliver: suspend (WebRtcSignal) -> Unit) {
            background.launch { from.transport.outgoingSignals.map { it.signal }.collect { deliver(it) } }
        }

        /** Alice and Bob, each one's signals going straight to the other. */
        suspend fun pair(): Pair<TestPeer, TestPeer> {
            val alice = peer(peerA)
            val bob = peer(peerB)
            relay(alice) { bob.transport.handleSignal(it) }
            relay(bob) { alice.transport.handleSignal(it) }
            return alice to bob
        }

        suspend fun awaitConnected(a: TestPeer, b: TestPeer) {
            withTimeout(30.seconds) {
                a.transport.sessionStates.first { it[b.id]?.phase == WebRtcSessionPhase.CONNECTED }
                b.transport.sessionStates.first { it[a.id]?.phase == WebRtcSessionPhase.CONNECTED }
            }
        }

        /** [at] sees its session with [of] end; the native stacks may report it CLOSED or FAILED. */
        suspend fun awaitEnded(at: TestPeer, of: TestPeer) {
            withTimeout(60.seconds) { at.transport.sessionStates.first { it[of.id]?.phase?.isTerminal == true } }
        }

        suspend fun awaitFailed(at: TestPeer, of: TestPeer, within: Duration): WebRtcSessionState = withTimeout(within) {
            at.transport.sessionStates.first { it[of.id]?.phase == WebRtcSessionPhase.FAILED }.getValue(of.id)
        }

        /** Sends an envelope over the connected session and returns it with what arrived. */
        suspend fun deliver(
            from: TestPeer,
            to: TestPeer,
            content: ByteArray = byteArrayOf(1),
        ): Pair<BinaryEnvelope, WebRtcIncomingEnvelope> = withTimeout(30.seconds) {
            coroutineScope {
                val sent = testEnvelope(content, from.id, to.id)
                val arrived = async(start = CoroutineStart.UNDISPATCHED) {
                    to.transport.incomingEnvelopes.first { it.envelope.packetId == sent.packetId }
                }
                from.transport.sendEnvelope(to.id, sent)
                sent to arrived.await()
            }
        }

        /** Runs [open], waits until both ends are connected, and sends an envelope each way. */
        suspend fun exchange(a: TestPeer, b: TestPeer, open: CoroutineScope.() -> Unit = {}) {
            coroutineScope {
                open()
                awaitConnected(a, b)
                deliver(a, b)
                deliver(b, a)
            }
        }

        suspend fun close() {
            background.cancel()
            peers.forEach { it.close() }
        }
    }

    private fun peersTest(block: suspend Peers.() -> Unit) = runBlocking<Unit> {
        val peers = Peers()
        try {
            peers.block()
        } finally {
            peers.close()
        }
    }

    private fun iceUfrag(sdp: String): String? =
        sdp.lineSequence().firstOrNull { it.startsWith("a=ice-ufrag:") }?.substringAfter(':')?.trim()

    private enum class RelayPhase { PASS, STUCK, GLARE }

    private companion object {
        val ANSWER_TIMEOUT = 3.seconds

        /** The smaller id, so the impolite side of a glare. */
        val peerA = PeerId("a".repeat(64))
        val peerB = PeerId("b".repeat(64))
    }
}
