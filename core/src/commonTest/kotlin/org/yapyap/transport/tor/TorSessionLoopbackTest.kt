package org.yapyap.transport.tor

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.yapyap.protocol.TorEndpoint
import org.yapyap.transport.TransportException
import org.yapyap.transport.session.SessionPhase
import org.yapyap.transport.session.connectedKeys
import org.yapyap.transport.testEnvelope
import org.yapyap.transport.tor.backend.LoopbackTorBackend
import org.yapyap.transport.tor.backend.TorBackendConfig
import org.yapyap.transport.tor.backend.TorStreamRecordType
import org.yapyap.transport.tor.backend.writeTorStreamRecord
import org.yapyap.transport.tor.transport.DefaultTorTransport
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Tor sessions (long-lived streams) end to end over [LoopbackTorBackend]: real TCP on
 * 127.0.0.1 and the real record protocol, no Tor daemon, so these run in the default suite.
 */
class TorSessionLoopbackTest {

    @Test
    fun openSession_connects_andCarriesEnvelopesBothWays() = loopbackTest {
        val a = transport()
        val b = transport()
        a.start()
        val endpointB = b.start()

        a.openSession(endpointB)
        awaitPhase(a, endpointB, SessionPhase.CONNECTED)
        assertTrue(a.hasSession(endpointB))

        val sent = testEnvelope()
        val atB = received(b, sent) { a.send(endpointB, sent) }
        val link = assertNotNull(atB.link, "a session envelope names the stream it came on")

        // B answers on that stream without dialing A (it has no session to A of its own).
        val reply = testEnvelope()
        val atA = received(a, reply) { b.send(atB.source, reply, via = link) }
        assertEquals(endpointB, atA.source, "on our own dialed stream the source is the endpoint we dialed")
        assertNotNull(atA.link)
    }

    @Test
    fun inboundStream_isNoSession_untilAdopted() = loopbackTest {
        val a = transport()
        val b = transport()
        val endpointA = a.start()
        val endpointB = b.start()
        a.openSession(endpointB)
        awaitPhase(a, endpointB, SessionPhase.CONNECTED)

        val first = testEnvelope()
        val link = assertNotNull(received(b, first) { a.send(endpointB, first) }.link)
        assertFalse(b.hasSession(endpointA), "an unauthenticated inbound stream is not a session")
        assertFalse(
            b.adoptInbound(link, TorEndpoint("someone-else.onion", 80)),
            "only for the endpoint it claims",
        )

        assertTrue(b.adoptInbound(link, endpointA))
        assertTrue(b.hasSession(endpointA))
        assertEquals(SessionPhase.CONNECTED, b.sessionStates.value[endpointA]?.phase)

        // B's own traffic to A now rides A's stream: it arrives on A's dialed link.
        val ping = testEnvelope()
        val atA = received(a, ping) { b.send(endpointA, ping) }
        assertNotNull(atA.link, "sent on the adopted stream, not as a one-shot frame")
    }

    @Test
    fun farEndStartedAgain_whileItsOldStreamLooksOpen_countsAsConnectedAnew() = loopbackTest {
        val b = transport()
        val farEnd = backend()
        val endpointA = farEnd.start()
        val endpointB = b.start()

        dialAndBeAdopted(farEnd, endpointB, by = b, self = endpointA)
        val ups = Channel<TorEndpoint>(Channel.UNLIMITED)
        background.launch { b.sessionStates.connectedKeys().collect { ups.send(it) } }
        assertEquals(endpointA, withTimeout(10.seconds) { ups.receive() })

        dialAndBeAdopted(farEnd, endpointB, by = b, self = endpointA)
        assertEquals(endpointA, withTimeout(10.seconds) { ups.receive() })
    }

    /**
     * A transport and a far end, both started, whose onion sorts higher: the link the transport dials is the one the
     * pair keeps. Both ports are drawn anew each time, since the OS gives out low ones first and one near their top has
     * hardly any above it.
     */
    private suspend fun TorLoopback.transportBelowItsFarEnd(): Pair<DefaultTorTransport, LoopbackTorBackend> {
        repeat(200) {
            val transport = transport()
            val farEnd = backend()
            val own = transport.start()
            if (farEnd.start().onionAddress > own.onionAddress) return transport to farEnd
            farEnd.stop()
            transport.stop()
        }
        fail("the far end's onion never sorted above")
    }

    @Test
    fun farEndStartedAgain_itsOldStreamSilent_sendsTakeTheNewOne() = loopbackTest {
        val (b, farEnd) = transportBelowItsFarEnd()
        val endpointB = checkNotNull(b.localTorEndpoint)
        val endpointA = checkNotNull(farEnd.publishedLocalEndpoint)

        b.openSession(endpointA)
        val old = farEnd.incomingStreams.first().duplex
        writeTorStreamRecord(old.output, TorStreamRecordType.ACCEPT)
        old.output.flush()
        awaitPhase(b, endpointA, SessionPhase.CONNECTED)

        val fresh = dialAndBeAdopted(farEnd, endpointB, by = b, self = endpointA)
        val sent = testEnvelope()
        b.send(endpointA, sent)
        assertContentEquals(sent.encode(), awaitRecord(fresh, TorStreamRecordType.DATA).payload)
    }

    @Test
    fun bothStreamsAlive_theOneDialedByTheLowerOnionIsKept() = loopbackTest {
        val (b, farEnd) = transportBelowItsFarEnd()
        val endpointB = checkNotNull(b.localTorEndpoint)
        val endpointA = checkNotNull(farEnd.publishedLocalEndpoint)

        b.openSession(endpointA)
        val ours = farEnd.incomingStreams.first().duplex
        writeTorStreamRecord(ours.output, TorStreamRecordType.ACCEPT)
        ours.output.flush()
        val connected = awaitPhase(b, endpointA, SessionPhase.CONNECTED)

        dialAndBeAdopted(farEnd, endpointB, by = b, self = endpointA)
        // Asked whether it still lives, our stream answers and is the session again.
        awaitRecord(ours, TorStreamRecordType.ECHO)
        writeTorStreamRecord(ours.output, TorStreamRecordType.KEEPALIVE)
        ours.output.flush()
        b.sessionStatesOf(endpointA).first { it.connection == connected.connection }

        val sent = testEnvelope()
        b.send(endpointA, sent)
        assertContentEquals(sent.encode(), awaitRecord(ours, TorStreamRecordType.DATA).payload)
    }

    @Test
    fun sendWaitingOnADial_leavesOnTheStreamThePeerOpenedMeanwhile() = loopbackTest {
        val b = transport()
        val endpointB = b.start()
        val farEnd = backend()
        val endpointA = farEnd.start()

        val sent = testEnvelope()
        // Never accepted, so the dial stays under way.
        val sending = background.async(start = CoroutineStart.UNDISPATCHED) { b.send(endpointA, sent) }
        farEnd.incomingStreams.first()

        val fresh = dialAndBeAdopted(farEnd, endpointB, by = b, self = endpointA)
        assertContentEquals(sent.encode(), awaitRecord(fresh, TorStreamRecordType.DATA).payload)
        sending.await()
    }

    @Test
    fun farEndStopping_closesTheSession() = loopbackTest {
        val a = transport()
        val b = transport()
        a.start()
        val endpointB = b.start()
        a.openSession(endpointB)
        awaitPhase(a, endpointB, SessionPhase.CONNECTED)

        b.stop()
        awaitPhase(a, endpointB, SessionPhase.CLOSED)
        assertFalse(a.hasSession(endpointB))
    }

    @Test
    fun dialToNobody_fails() = loopbackTest {
        val a = transport()
        a.start()
        val dead = TorEndpoint("loopback-${freePort()}.onion", 80)
        a.openSession(dead)
        assertNotNull(awaitPhase(a, dead, SessionPhase.FAILED).reason)
        assertFalse(a.hasSession(dead))
    }

    @Test
    fun silentFarEnd_isClosedAfterTheIdleTimeout() = loopbackTest(
        TorBackendConfig(
            sessionKeepaliveInterval = 100.milliseconds,
            sessionIdleTimeout = 600.milliseconds,
            sessionResponseTimeout = 300.milliseconds,
        ),
    ) {
        val a = transport()
        a.start()
        val endpoint = silentPeer()
        a.openSession(endpoint)
        awaitPhase(a, endpoint, SessionPhase.CONNECTED)
        val closed = awaitPhase(a, endpoint, SessionPhase.CLOSED)
        assertTrue(closed.reason.orEmpty().contains("nothing received"), "closed by the idle check: ${closed.reason}")
    }

    /** Keepalives and the idle timeout out of the way, so only the answer to a send decides. */
    private val answerWithinHalfASecond = TorBackendConfig(
        sessionKeepaliveInterval = 10.seconds,
        sessionIdleTimeout = 1.hours,
        sessionResponseTimeout = 500.milliseconds,
    )

    @Test
    fun farEndThatStopsAnswering_isClosedSoonAfterASend_notAfterTheIdleTimeout() =
        loopbackTest(answerWithinHalfASecond) {
            val a = transport()
            a.start()
            val endpoint = silentPeer()
            a.openSession(endpoint)
            awaitPhase(a, endpoint, SessionPhase.CONNECTED)

            a.send(endpoint, testEnvelope())
            val closed = awaitPhase(a, endpoint, SessionPhase.CLOSED)
            assertTrue(closed.reason.orEmpty().contains("no answer"), "closed by the response check: ${closed.reason}")
        }

    @Test
    fun liveFarEnd_answersTheEcho_andTheSessionStays() = loopbackTest(answerWithinHalfASecond) {
        val a = transport()
        val b = transport()
        a.start()
        val endpointB = b.start()
        a.openSession(endpointB)
        awaitPhase(a, endpointB, SessionPhase.CONNECTED)

        // B never sends an envelope back (no ACK at this layer): only its echo answer.
        a.send(endpointB, testEnvelope())
        assertStaysOpen(a, endpointB, 1_500.milliseconds)
    }

    @Test
    fun bothSidesDialing_endUpOnOneStream_andStayConnected() = loopbackTest {
        val a = transport()
        val b = transport()
        val endpointA = a.start()
        val endpointB = b.start()
        a.openSession(endpointB)
        b.openSession(endpointA)
        awaitPhase(a, endpointB, SessionPhase.CONNECTED)
        awaitPhase(b, endpointA, SessionPhase.CONNECTED)

        // Each side learns (by the upper layer's authentication) that the other's stream is real.
        suspend fun adoptFrom(
            receiver: DefaultTorTransport,
            sender: DefaultTorTransport,
            senderEndpoint: TorEndpoint,
            receiverEndpoint: TorEndpoint,
        ) {
            val hello = testEnvelope()
            val arrived = received(receiver, hello) { sender.send(receiverEndpoint, hello) }
            receiver.adoptInbound(arrived.link!!, senderEndpoint)
        }
        adoptFrom(b, a, endpointA, endpointB)
        adoptFrom(a, b, endpointB, endpointA)

        assertStaysOpen(a, endpointB, 300.milliseconds)
        assertTrue(b.hasSession(endpointA))
        val probe = testEnvelope()
        received(b, probe) { a.send(endpointB, probe) }
    }

    @Test
    fun sendWithoutASession_dialsAStream_andTheReplyRidesIt() = loopbackTest {
        val a = transport()
        val b = transport()
        a.start()
        val endpointB = b.start()
        assertFalse(a.hasSession(endpointB))

        val sent = testEnvelope()
        val atB = received(b, sent) { a.send(endpointB, sent) }
        val link = assertNotNull(atB.link, "dialed on demand: a stream, not a one-shot frame")

        val reply = testEnvelope()
        received(a, reply) { b.send(atB.source, reply, via = link) }
    }

    @Test
    fun sendToNobody_throwsTheDialFailure() = loopbackTest {
        val a = transport()
        a.start()
        val dead = TorEndpoint("loopback-${freePort()}.onion", 80)
        assertFailsWith<TransportException.LoopbackError> { a.send(dead, testEnvelope()) }
        assertFalse(a.hasSession(dead))
    }

    @Test
    fun linksNobodyAskedFor_closeOnceUnused_requestedOnesStay() {
        val config = TorBackendConfig(
            sessionKeepaliveInterval = 100.milliseconds,
            sessionIdleTimeout = 5.seconds,
            sessionResponseTimeout = 2.seconds,
            transientLinkIdleTimeout = 500.milliseconds,
        )
        loopbackTest(config) {
            val a = transport()
            // B's end is transient too; were its timeout the same, either end could close first.
            val b = transport(config.copy(transientLinkIdleTimeout = 1.minutes))
            val c = transport()
            val endpointA = a.start()
            val endpointB = b.start()
            val endpointC = c.start()

            a.send(endpointB, testEnvelope()) // on demand: transient
            a.openSession(endpointC) // asked for: kept
            awaitPhase(a, endpointC, SessionPhase.CONNECTED)
            assertTrue(a.hasSession(endpointB))
            // C's end is unadopted (so transient) until the upper layer authenticates A on it.
            val hello = testEnvelope()
            val atC = received(c, hello) { a.send(endpointC, hello) }
            assertTrue(c.adoptInbound(atC.link!!, endpointA))

            val closed = awaitPhase(a, endpointB, SessionPhase.CLOSED)
            assertTrue(closed.reason.orEmpty().contains("transient"), "closed as unused: ${closed.reason}")
            assertStaysOpen(a, endpointC, 1_000.milliseconds)
        }
    }

    @Test
    fun unadoptedInboundStreams_areCapped() = loopbackTest {
        val hub = transport(TorBackendConfig(maxUnadoptedInbound = 2))
        val dialers = List(3) { transport() }
        val endpointHub = hub.start()
        dialers.forEach { it.start() }
        dialers.take(2).forEach { dialer ->
            dialer.openSession(endpointHub)
            awaitPhase(dialer, endpointHub, SessionPhase.CONNECTED)
        }
        dialers[2].openSession(endpointHub)
        assertNotNull(awaitPhase(dialers[2], endpointHub, SessionPhase.FAILED).reason)
    }

    /**
     * The scenario the session design exists for: one device fanning a packet out to 40
     * peers, a quarter of which are gone. With sessions held open, the live peers get it
     * in about one write each, and the dead ones cost nothing at send time.
     */
    @Test
    fun fanOutToFortyPeers_withDeadOnesMixedIn_isNotHeldUp() = loopbackTest {
        val hub = transport()
        val peers = List(30) { transport() }
        hub.start()
        val live = peers.map { it.start() }
        val dead = List(10) { TorEndpoint("loopback-${freePort()}.onion", 80) }
        (live + dead).forEach { hub.openSession(it) }
        live.forEach { awaitPhase(hub, it, SessionPhase.CONNECTED) }
        dead.forEach { awaitPhase(hub, it, SessionPhase.FAILED) }

        val packet = testEnvelope()
        coroutineScope {
            val arrivals = peers.map { peer ->
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(10.seconds) { peer.incoming.first { it.envelope.packetId == packet.packetId } }
                }
            }
            val started = TimeSource.Monotonic.markNow()
            (live + dead).filter { hub.hasSession(it) }.map { async { hub.send(it, packet) } }.awaitAll()
            arrivals.awaitAll()
            val elapsed = started.elapsedNow()
            assertTrue(elapsed < 2.seconds, "fan-out took $elapsed")
        }
    }
}
