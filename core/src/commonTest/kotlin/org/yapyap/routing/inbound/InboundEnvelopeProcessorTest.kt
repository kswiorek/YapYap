package org.yapyap.routing.inbound

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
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
import org.yapyap.routing.router.UserTraffic
import org.yapyap.routing.router.outboxProcessorUnderTest
import org.yapyap.routing.router.testTorPeers
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

class InboundEnvelopeProcessorTest {

    private val localDevice = PeerId("later-local-device")
    private val remoteDevice = PeerId("later-remote-device")
    private val remoteAccount = AccountId("later-remote-account")
    private val now = epochSeconds(10_000L)

    private fun packet(type: PacketType) = BinaryEnvelope(
        packetId = Uuid.random(),
        packetType = type,
        dispositionRequested = true,
        createdAt = now,
        expiresAt = now + 1.hours,
        source = remoteDevice,
        target = localDevice,
        routingHeader = byteArrayOf(1, 2, 3),
        content = ByteArray(0),
        signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
    )

    /** The processor with every packet handled as [result]: later, once [work] is done, unless it is given. */
    private inner class Rig(result: InboundHandleResult? = null) {
        val work = CompletableDeferred<InboundHandleResult>()
        val userTraffic: UserTraffic
        private val tor = RecordingTorTransport()
        val processor: InboundEnvelopeProcessor
        val inbound = packet(PacketType.MESSAGE)

        init {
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
            userTraffic = ctx.userTraffic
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
            val handler = InboundEnvelopeHandler { result ?: InboundHandleResult.Later { work.await() } }
            val availability = PeerAvailabilityRegistry(clock, config, FakePeerAvailabilityStore())
            processor = InboundEnvelopeProcessor(
                ctx = ctx,
                systemSender = systemSender,
                routes = identity,
                packetDeduplicator = dedup,
                handlers = mapOf(PacketType.MESSAGE to handler, PacketType.SYSTEM to handler),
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
        }

        fun answers() = tor.sendsExcludingHeartbeat().map { SystemPayload.decode(it.second.routingHeader) }
    }

    @Test
    fun laterResult_isAnsweredWhenTheWorkEnds_andARepeatMeanwhileIsNot() = runTest {
        val r = Rig()
        r.processor.startDispositions(backgroundScope)

        // Returns although the work isn't done.
        r.processor.handle(r.inbound, RouterTransport.TOR)
        r.processor.handle(r.inbound, RouterTransport.TOR)
        runCurrent()
        assertTrue(r.answers().isEmpty(), "${r.answers()}")

        r.work.complete(InboundHandleResult.Rejected(PacketNackReason.UNAVAILABLE))
        runCurrent()
        assertEquals(PacketNackReason.UNAVAILABLE, assertIs<SystemPayload.PacketNack>(r.answers().single()).reason)

        r.processor.handle(r.inbound, RouterTransport.TOR)
        runCurrent()
        assertEquals(2, r.answers().size, "a repeat after the answer is answered the same")
        assertIs<SystemPayload.PacketNack>(r.answers().last())
    }

    @Test
    fun laterResult_stoppedBeforeTheAnswer_aRepeatIsHandledAfresh() = runTest {
        val r = Rig()
        r.processor.startDispositions(backgroundScope)
        r.processor.handle(r.inbound, RouterTransport.TOR)
        runCurrent()

        r.processor.stopDispositions()?.join()
        r.processor.startDispositions(backgroundScope)
        r.work.complete(InboundHandleResult.Rejected(PacketNackReason.UNAVAILABLE))
        r.processor.handle(r.inbound, RouterTransport.TOR)
        runCurrent()

        assertIs<SystemPayload.PacketNack>(r.answers().single(), "not acknowledged as a repeat")
    }

    @Test
    fun handle_messageCountsAsTraffic_aSystemPacketDoesNot() = runTest {
        val r = Rig(InboundHandleResult.Success())

        r.processor.handle(packet(PacketType.SYSTEM), RouterTransport.TOR)
        assertNull(r.userTraffic.lastAt.value)

        r.processor.handle(r.inbound, RouterTransport.TOR)
        assertEquals(now, r.userTraffic.lastAt.value)
    }

    @Test
    fun handle_rejectedMessage_doesNotCountAsTraffic() = runTest {
        val r = Rig(InboundHandleResult.Rejected(PacketNackReason.DECLINED))

        r.processor.handle(r.inbound, RouterTransport.TOR)

        assertNull(r.userTraffic.lastAt.value)
    }
}
