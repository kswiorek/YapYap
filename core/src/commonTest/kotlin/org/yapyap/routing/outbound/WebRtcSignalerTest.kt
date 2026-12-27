package org.yapyap.routing.outbound

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.yapyap.crypto.e2ee.testTransportLimits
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
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.router.FakeIdentityResolverForRouter
import org.yapyap.routing.router.FileLimits
import org.yapyap.routing.router.PassthroughFakeEnvelopeProtectionService
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.router.testTorPeers
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import org.yapyap.transport.webrtc.types.OutgoingWebRtcSignal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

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
        val identity = FakeIdentityResolverForRouter(
            localDevice = DeviceIdentity(
                deviceId = localPeer,
                signingKey = SigningPublicKey(byteArrayOf(1)),
                encryptionKey = EncryptionPublicKey(byteArrayOf(2)),
            ),
            peersByAccount = mapOf(AccountId("signaler-account") to listOf(remotePeer, gonePeer)),
            torByPeer = mutableMapOf(
                remotePeer to TorEndpoint("peer.onion", 80),
                gonePeer to TorEndpoint("gone.onion", 80),
            ),
        )
        val routerConfig = RouterConfig()
        val passthrough = PassthroughFakeEnvelopeProtectionService()
        val signals = RecordingSignalProtection(passthrough.signal)
        val ctx = RoutingContext(
            localIdentity = identity,
            localDeviceId = localPeer,
            devices = identity,
            torTransport = tor,
            webRtcTransport = webRtc,
            torPeers = testTorPeers(identity, tor),
            transportLimits = testTransportLimits(),
            fileLimits = FileLimits(220 * 1024, 220 * 1024, maxSealBytes = 64 * 1024),
            envelopeProtections = EnvelopeProtections(
                hop = passthrough.hop,
                signal = signals,
                message = passthrough.message,
                bootstrap = passthrough.bootstrap,
                file = passthrough.file,
            ),
            clock = clock,
            routerConfig = MutableStateFlow(routerConfig),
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
    fun signal_overSessionWithOpenSession_sendsOverWebRtcOnly() = runBlocking {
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
    fun signal_routingHeaderNamesTheKindAndBothSessions() = runBlocking {
        val s = setup()
        val signal = testSignal()

        s.signaler.signal(signal, overSession = false)

        val (_, envelope) = s.tor.sends.single()
        assertEquals(SignalHeader.of(signal), SignalHeader.decode(envelope.routingHeader))
    }

    @Test
    fun signal_notOverSession_sendsOverTor() = runBlocking {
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
    fun signal_overSessionWithoutOpenSession_sendsOverTor() = runBlocking {
        val s = setup()

        s.signaler.signal(testSignal(), overSession = true)

        assertTrue(s.webRtc.sendEnvelopeCalls.isEmpty())
        assertEquals(1, s.tor.sends.size)
        val (_, envelope) = s.tor.sends.single()
        assertEquals(PacketType.SIGNAL, envelope.packetType)
        assertEquals(remotePeer, envelope.target)
    }

    @Test
    fun signal_webRtcSendFails_fallsBackToTor() = runBlocking {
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
    fun runIn_collectsOutgoingSignals_andRoutesEachByItsFlag() = runBlocking {
        val s = setup()
        s.webRtc.simulateEnvelopeChannelOpen(remotePeer)
        val job = s.signaler.runIn(this)
        try {
            yield() // let the signaler subscribe before anything is emitted
            s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(testSignal(payload = 11), overSession = true))
            s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(testSignal(payload = 22), overSession = false))

            var waited = 0
            while ((s.webRtc.sendEnvelopeCalls.size < 1 || s.tor.sends.size < 1) && waited < 1_000) {
                yield()
                waited++
            }

            assertEquals(1, s.webRtc.sendEnvelopeCalls.size)
            assertEquals(1, s.tor.sends.size)
            val (_, webRtcEnvelope) = s.webRtc.sendEnvelopeCalls.single()
            assertEquals(PacketType.SIGNAL, webRtcEnvelope.packetType)
            assertEquals(remotePeer, webRtcEnvelope.target)
            val (_, torEnvelope) = s.tor.sends.single()
            assertEquals(PacketType.SIGNAL, torEnvelope.packetType)
            assertEquals(remotePeer, torEnvelope.target)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun runIn_oneTargetsSendHangs_theOtherTargetsSignalGoes() = runBlocking {
        val s = setup()
        s.tor.beforeSend = { endpoint, _ -> if (endpoint.onionAddress == "gone.onion") awaitCancellation() }
        val job = s.signaler.runIn(this)
        try {
            yield() // let the signaler subscribe before anything is emitted
            s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(testSignal(target = gonePeer), overSession = false))
            s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(testSignal(), overSession = false))

            withTimeout(5.seconds) { while (s.tor.sends.none { it.first.onionAddress == "peer.onion" }) yield() }
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun runIn_peerCannotBeReached_nothingIsSealedForIt() = runBlocking {
        val s = setup()
        s.tor.beforeConnect = { endpoint -> if (endpoint.onionAddress == "gone.onion") error("unreachable") }
        val job = s.signaler.runIn(this)
        try {
            yield() // let the signaler subscribe before anything is emitted
            repeat(3) { s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(testSignal(target = gonePeer), overSession = false)) }
            s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(testSignal(), overSession = false))

            withTimeout(5.seconds) { while (s.tor.connectCalls.size < 4 || s.tor.sends.isEmpty()) yield() }

            assertEquals(listOf(remotePeer), s.signals.sealedFor)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun runIn_signalWhoseSessionEndedWhileThePeerWasDialed_isNotSealed() = runBlocking {
        val s = setup()
        val signal = testSignal()
        s.tor.beforeConnect = { s.webRtc.endedSessions += signal.sourceSession }
        val job = s.signaler.runIn(this)
        try {
            yield() // let the signaler subscribe before anything is emitted
            s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(signal, overSession = false))
            s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(testSignal(target = gonePeer), overSession = false))

            withTimeout(5.seconds) { while (s.tor.sends.isEmpty()) yield() }

            assertEquals(listOf(gonePeer), s.signals.sealedFor)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun runIn_signalWhoseSessionEndedWhileItWaited_isNotSent_andTheNextIs() = runBlocking {
        val s = setup()
        val ended = testSignal(payload = 11)
        val live = testSignal(payload = 22)
        s.webRtc.endedSessions += ended.sourceSession
        val job = s.signaler.runIn(this)
        try {
            yield() // let the signaler subscribe before anything is emitted
            s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(ended, overSession = false))
            s.webRtc.emitOutgoingSignal(OutgoingWebRtcSignal(live, overSession = false))

            var waited = 0
            while (s.tor.sends.isEmpty() && waited < 1_000) {
                yield()
                waited++
            }

            val (_, envelope) = s.tor.sends.single()
            assertEquals(SignalHeader.of(live), SignalHeader.decode(envelope.routingHeader))
        } finally {
            job.cancelAndJoin()
        }
    }
}
