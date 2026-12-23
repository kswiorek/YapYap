package org.yapyap.routing.inbound

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.testTransportLimits
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.outbound.EnvelopeDispatcher
import org.yapyap.routing.outbound.SystemSender
import org.yapyap.routing.policy.LinkPreferencePolicy
import org.yapyap.routing.presence.FakePeerAvailabilityStore
import org.yapyap.routing.presence.PeerAvailabilityRegistry
import org.yapyap.routing.presence.PingProvider
import org.yapyap.routing.router.FakeFrontierSnapshotProvider
import org.yapyap.routing.router.FakeIdentityResolverForRouter
import org.yapyap.routing.router.FileLimits
import org.yapyap.routing.router.InMemoryPacketDeduplicator
import org.yapyap.routing.router.InboundHandleResult
import org.yapyap.routing.router.PassthroughFakeEnvelopeProtectionService
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RouterTransport
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.router.outboxProcessorUnderTest
import org.yapyap.routing.router.testTorPeers
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

/** [InboundHandleResult.Later]: the answer waits for the work, inbound handling doesn't, and a repeat gets none. */
class InboundLaterAnswerTest {

    private val localDevice = PeerId("later-local-device")
    private val remoteDevice = PeerId("later-remote-device")
    private val remoteAccount = AccountId("later-remote-account")
    private val now = epochSeconds(10_000L)

    @Test
    fun laterResult_isAnsweredWhenTheWorkEnds_andARepeatMeanwhileIsNot() = runTest {
        val clock = FakeClock(now)
        val local = DeviceIdentity(
            localDevice,
            SigningPublicKey(byteArrayOf(1)),
            EncryptionPublicKey(byteArrayOf(2)),
        )
        val identity = FakeIdentityResolverForRouter(
            localDevice = local,
            peersByAccount = mapOf(remoteAccount to listOf(remoteDevice)),
            torByPeer = mutableMapOf(remoteDevice to TorEndpoint("remote.onion", 80)),
        )
        val tor = RecordingTorTransport()
        val webRtc = RecordingWebRtcTransport()
        val config = MutableStateFlow(RouterConfig())
        val ctx = RoutingContext(
            localIdentity = identity,
            localDeviceId = localDevice,
            devices = identity,
            torTransport = tor,
            webRtcTransport = webRtc,
            torPeers = testTorPeers(identity, tor),
            transportLimits = testTransportLimits(),
            fileLimits = FileLimits(220 * 1024, 220 * 1024, maxSealBytes = 64 * 1024),
            envelopeProtections = PassthroughFakeEnvelopeProtectionService(),
            clock = clock,
            routerConfig = config,
        )
        val dedup = InMemoryPacketDeduplicator()
        val dispatcher = EnvelopeDispatcher(ctx)
        val policy = LinkPreferencePolicy(config)
        val outboxProcessor = outboxProcessorUnderTest(
            tor = tor,
            webRtc = webRtc,
            identity = identity,
            clock = clock,
            routerConfig = config.value,
        )
        val systemSender = SystemSender(ctx, policy, dispatcher, dedup)
        val work = CompletableDeferred<InboundHandleResult>()
        val handler = InboundEnvelopeHandler { InboundHandleResult.Later { work.await() } }
        val availability = PeerAvailabilityRegistry(clock, config, FakePeerAvailabilityStore())
        val processor = InboundEnvelopeProcessor(
            ctx = ctx,
            systemSender = systemSender,
            routes = identity,
            packetDeduplicator = dedup,
            handlers = mapOf(PacketType.MESSAGE to handler),
            outboxProcessor = outboxProcessor,
            peerAvailabilityRegistry = availability,
            pingProvider = PingProvider(
                ctx,
                config,
                FakeFrontierSnapshotProvider(),
                systemSender,
                availability,
            ),
        )
        val inbound = BinaryEnvelope(
            packetId = Uuid.random(),
            packetType = PacketType.MESSAGE,
            dispositionRequested = true,
            createdAt = now,
            expiresAt = now + 1.hours,
            source = remoteDevice,
            target = localDevice,
            routingHeader = byteArrayOf(1, 2, 3),
            content = ByteArray(0),
            signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
        )
        fun answers() = tor.sendsExcludingHeartbeat().map { SystemPayload.decode(it.second.routingHeader) }
        processor.startDispositions(backgroundScope)

        // Returns although the work isn't done.
        processor.handle(inbound, RouterTransport.TOR)
        processor.handle(inbound, RouterTransport.TOR)
        runCurrent()
        assertTrue(answers().isEmpty(), "${answers()}")

        work.complete(InboundHandleResult.Rejected(PacketNackReason.UNAVAILABLE))
        runCurrent()
        assertEquals(PacketNackReason.UNAVAILABLE, assertIs<SystemPayload.PacketNack>(answers().single()).reason)

        processor.handle(inbound, RouterTransport.TOR)
        runCurrent()
        assertEquals(2, answers().size, "a repeat after the answer is answered the same")
        assertIs<SystemPayload.PacketNack>(answers().last())
    }
}
