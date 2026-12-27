package org.yapyap.routing.outbound

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protection.envelope.WebRtcSignalProtection
import org.yapyap.protection.service.EnvelopeProtections
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.SignalHeader
import org.yapyap.protocol.envelopes.WebRtcSessionId
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.protocol.envelopes.WebRtcSignalKind
import org.yapyap.routing.router.passthroughProtections
import org.yapyap.routing.router.testRoutingContext
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import org.yapyap.transport.webrtc.types.OutgoingWebRtcSignal

@OptIn(ExperimentalCoroutinesApi::class)
class WebRtcSignalerTest {

    private val localPeer =
        PeerId("signalertestlocalaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val remotePeer =
        PeerId("signalertestremoteAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
    private val gonePeer =
        PeerId("signalertestgoneBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB")
    private val nowSeconds = 10_000L
    private val now = epochSeconds(nowSeconds)

    private class Setup(
        val tor: RecordingTorTransport,
        val webRtc: RecordingWebRtcTransport,
        val signaler: WebRtcSignaler,
        val signals: RecordingSignalProtection,
    )

    private class RecordingSignalProtection(private val inner: WebRtcSignalProtection) : WebRtcSignalProtection by inner {
        val sealedFor = mutableListOf<PeerId>()

        override suspend fun seal(signal: WebRtcSignal): ByteArray {
            sealedFor += signal.target
            return inner.seal(signal)
        }
    }

    private fun setup(): Setup {
        val tor = RecordingTorTransport()
        val webRtc = RecordingWebRtcTransport()
        val clock = FakeClock(now)
        val identity = FakeIdentities(
            localPeer,
            devices = mapOf(AccountId("signaler-account") to listOf(remotePeer, gonePeer)),
            torEndpoints = mapOf(
                remotePeer to TorEndpoint("peer.onion", 80),
                gonePeer to TorEndpoint("gone.onion", 80),
            ),
        )
        val passthrough = passthroughProtections()
        val signals = RecordingSignalProtection(passthrough.signal)
        val ctx = testRoutingContext(
            identity,
            tor,
            webRtc,
            clock,
            protections = EnvelopeProtections(
                hop = passthrough.hop,
                signal = signals,
                message = passthrough.message,
                bootstrap = passthrough.bootstrap,
                file = passthrough.file,
            ),
        )
        return Setup(tor, webRtc, WebRtcSignaler(ctx, EnvelopeDispatcher(ctx)), signals)
    }

    private fun testSignal(payload: Byte = 7, target: PeerId = remotePeer): WebRtcSignal = WebRtcSignal(
        kind = WebRtcSignalKind.OFFER,
        source = localPeer,
        target = target,
        sourceSession = WebRtcSessionId.next(),
        targetSession = WebRtcSessionId.next(),
        payload = byteArrayOf(payload),
    )

    @Test
    fun signal_overSessionWithOpenSession_sendsOverWebRtcOnly() = runTest {
        val s = setup()
        s.webRtc.simulateEnvelopeChannelOpen(remotePeer)

        s.signaler.signal(testSignal(), overSession = true)

        assertEquals(1, s.webRtc.sendEnvelopeCalls.size)
        val (target, envelope) = s.webRtc.sendEnvelopeCalls.single()
        assertEquals(remotePeer, target)
        assertEquals(PacketType.SIGNAL, envelope.packetType)
        assertEquals(remotePeer, envelope.target)
        assertTrue(s.tor.sends.isEmpty())
    }

    @Test
    fun signal_routingHeaderNamesTheKindAndBothSessions() = runTest {
        val s = setup()
        val signal = testSignal()

        s.signaler.signal(signal, overSession = false)

        val (_, envelope) = s.tor.sends.single()
        assertEquals(SignalHeader.of(signal), SignalHeader.decode(envelope.routingHeader))
    }

    @Test
    fun signal_notOverSession_sendsOverTor() = runTest {
        val s = setup()
        s.webRtc.simulateEnvelopeChannelOpen(remotePeer)

        s.signaler.signal(testSignal(), overSession = false)

        assertTrue(s.webRtc.sendEnvelopeCalls.isEmpty())
        assertEquals(1, s.tor.sends.size)
        val (_, envelope) = s.tor.sends.single()
        assertEquals(PacketType.SIGNAL, envelope.packetType)
        assertEquals(remotePeer, envelope.target)
    }

    @Test
    fun signal_overSessionWithoutOpenSession_sendsOverTor() = runTest {
        val s = setup()

        s.signaler.signal(testSignal(), overSession = true)

        assertTrue(s.webRtc.sendEnvelopeCalls.isEmpty())
        assertEquals(1, s.tor.sends.size)
        val (_, envelope) = s.tor.sends.single()
        assertEquals(PacketType.SIGNAL, envelope.packetType)
        assertEquals(remotePeer, envelope.target)
    }

    @Test
    fun signal_webRtcSendFails_fallsBackToTor() = runTest {
        val s = setup()
        s.webRtc.simulateEnvelopeChannelOpen(remotePeer)
        s.webRtc.sendEnvelopeFailure = IllegalStateException("simulated direct send failure")

        s.signaler.signal(testSignal(), overSession = true)

        assertEquals(1, s.webRtc.sendEnvelopeCalls.size)
        assertEquals(1, s.tor.sends.size)
        val failedPacketId = s.webRtc.sendEnvelopeCalls.single().second.packetId
        val (torEndpoint, torEnvelope) = s.tor.sends.single()
        assertEquals(failedPacketId, torEnvelope.packetId)
        assertEquals(PacketType.SIGNAL, torEnvelope.packetType)
        assertEquals(remotePeer, torEnvelope.target)
        assertEquals(TorEndpoint("peer.onion", 80), torEndpoint)
    }

    @Test
    fun runIn_collectsOutgoingSignals_andRoutesEachByItsFlag() = runTest {
        val s = setup()
        s.webRtc.simulateEnvelopeChannelOpen(remotePeer)
        s.signaler.runIn(backgroundScope)
        runCurrent() // the signaler subscribes before anything is emitted
        s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(testSignal(payload = 11), overSession = true))
        s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(testSignal(payload = 22), overSession = false))

        runCurrent()

        assertEquals(1, s.webRtc.sendEnvelopeCalls.size)
        assertEquals(1, s.tor.sends.size)
        val (_, webRtcEnvelope) = s.webRtc.sendEnvelopeCalls.single()
        assertEquals(PacketType.SIGNAL, webRtcEnvelope.packetType)
        assertEquals(remotePeer, webRtcEnvelope.target)
        val (_, torEnvelope) = s.tor.sends.single()
        assertEquals(PacketType.SIGNAL, torEnvelope.packetType)
        assertEquals(remotePeer, torEnvelope.target)
    }

    @Test
    fun runIn_oneTargetsSendHangs_theOtherTargetsSignalGoes() = runTest {
        val s = setup()
        s.tor.beforeSend = { endpoint, _ -> if (endpoint.onionAddress == "gone.onion") awaitCancellation() }
        s.signaler.runIn(backgroundScope)
        runCurrent() // the signaler subscribes before anything is emitted
        s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(testSignal(target = gonePeer), overSession = false))
        s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(testSignal(), overSession = false))

        runCurrent()

        assertEquals(listOf("peer.onion"), s.tor.sends.map { it.first.onionAddress })
    }

    @Test
    fun runIn_peerCannotBeReached_nothingIsSealedForIt() = runTest {
        val s = setup()
        s.tor.beforeConnect = { endpoint -> if (endpoint.onionAddress == "gone.onion") error("unreachable") }
        s.signaler.runIn(backgroundScope)
        runCurrent() // the signaler subscribes before anything is emitted
        repeat(3) { s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(testSignal(target = gonePeer), overSession = false)) }
        s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(testSignal(), overSession = false))

        runCurrent()

        assertEquals(4, s.tor.connectCalls.size)
        assertEquals(1, s.tor.sends.size)
        assertEquals(listOf(remotePeer), s.signals.sealedFor)
    }

    @Test
    fun runIn_signalWhoseSessionEndedWhileThePeerWasDialed_isNotSealed() = runTest {
        val s = setup()
        val signal = testSignal()
        s.tor.beforeConnect = { s.webRtc.endedSessions += signal.sourceSession }
        s.signaler.runIn(backgroundScope)
        runCurrent() // the signaler subscribes before anything is emitted
        s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(signal, overSession = false))
        s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(testSignal(target = gonePeer), overSession = false))

        runCurrent()

        assertEquals(listOf(gonePeer), s.signals.sealedFor)
    }

    @Test
    fun runIn_signalWhoseSessionEndedWhileItWaited_isNotSent_andTheNextIs() = runTest {
        val s = setup()
        val ended = testSignal(payload = 11)
        val live = testSignal(payload = 22)
        s.webRtc.endedSessions += ended.sourceSession
        s.signaler.runIn(backgroundScope)
        runCurrent() // the signaler subscribes before anything is emitted
        s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(ended, overSession = false))
        s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(live, overSession = false))

        runCurrent()

        val (_, envelope) = s.tor.sends.single()
        assertEquals(SignalHeader.of(live), SignalHeader.decode(envelope.routingHeader))
    }
}
