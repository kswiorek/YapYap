package org.yapyap.routing.message

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.protection.MessageProtectionPair
import org.yapyap.protection.sampleMessageProtectionPair
import org.yapyap.protection.sampleTextPayload
import org.yapyap.protection.service.EnvelopeProtections
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageHeader
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.routing.router.FakeIdentityResolverForRouter
import org.yapyap.routing.router.InMemoryPacketDeduplicator
import org.yapyap.routing.router.InboundHandleResult
import org.yapyap.routing.router.PassthroughFakeEnvelopeProtectionService
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.testRoutingContext
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours

/** Message content over real ratchets, reaching its target by more than one route (docs/modules/envelope-redesign.md §3.3). */
@OptIn(ExperimentalCoroutinesApi::class)
class MessageInboundHandlerTest {
    private val clock = FakeClock(epochSeconds(10_000L))
    private val relay = PeerId("relay")

    private inner class Receiver(scope: TestScope, private val pair: MessageProtectionPair) {
        val packets = InMemoryPacketDeduplicator()
        val delivered = mutableListOf<DagPayload>()
        private val incoming = MutableSharedFlow<DagPayload>(extraBufferCapacity = 64)
        private val passthrough = PassthroughFakeEnvelopeProtectionService()
        private val ctx = testRoutingContext(
            identity = FakeIdentityResolverForRouter(testDeviceIdentity(pair.targetPeer)),
            tor = RecordingTorTransport(),
            webRtc = RecordingWebRtcTransport(),
            clock = clock,
            routerConfig = RouterConfig(),
            protections = EnvelopeProtections(
                hop = passthrough.hop,
                signal = passthrough.signal,
                message = pair.receiver,
                bootstrap = passthrough.bootstrap,
                file = passthrough.file,
            ),
        )
        private val handler = MessageInboundHandler(ctx, incoming, UnusedInbound, packets)

        init {
            scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) { incoming.collect { delivered += it } }
        }

        /** [content] as a packet of its own from [hop], handled as the inbound processor does. */
        suspend fun receive(content: ByteArray, hop: PeerId): InboundHandleResult {
            val envelope = buildSyncRoutingStack(testDeviceIdentity(hop)).ctx.envelope(
                packetType = PacketType.MESSAGE,
                target = pair.targetPeer,
                routingHeader = MessageHeader(origin = pair.sourcePeer, finalTarget = pair.targetPeer).encode(),
                content = content,
                expiresAt = clock.now() + 1.hours,
                dispositionRequested = true,
            )
            packets.firstSeen(envelope.packetId, envelope.source, clock.now())
            return handler.handle(envelope)
        }
    }

    private object UnusedInbound : MessageInbound {
        override suspend fun onTyping(source: PeerId, roomId: RoomId, intervalMillis: Int) = error("not used")
        override suspend fun onSpaceOffer(offer: SpaceOfferPayload.Offer, sourceDevice: PeerId) = error("not used")
        override suspend fun onSyncRequested(request: SyncPayload.Request, sourceDevice: PeerId) = error("not used")
        override suspend fun onReadState(state: ReadStatePayload, sourceDevice: PeerId) = error("not used")
        override suspend fun onRelayCopy(forward: BinaryEnvelope) = error("not used")
    }

    @Test
    fun handle_relayCopyAfterTheRatchetMovedOn_isAckedAndNotDeliveredAgain() = runTest {
        val pair = sampleMessageProtectionPair(DefaultCryptoProvider())
        val receiver = Receiver(this, pair)
        val payload = sampleTextPayload()
        suspend fun reply() = pair.sender.open(pair.receiver.seal(payload, pair.sourcePeer), pair.targetPeer)
        suspend fun send() = pair.sender.seal(payload, pair.targetPeer).also { receiver.receive(it, pair.sourcePeer) }

        send()
        reply()
        // Sent after a reply, so it carries no handshake any more.
        val content = send()
        reply()
        send()
        val deliveredBefore = receiver.delivered.size

        val result = receiver.receive(content, relay)

        assertIs<InboundHandleResult.Success>(result)
        assertEquals(3, deliveredBefore)
        assertEquals(deliveredBefore, receiver.delivered.size)
    }

    @Test
    fun handle_contentThatDidNotOpen_isDeferredAndNotTakenForOpened() = runTest {
        val pair = sampleMessageProtectionPair(DefaultCryptoProvider())
        val receiver = Receiver(this, pair)
        val payload = sampleTextPayload()
        val first = pair.sender.seal(payload, pair.targetPeer)
        pair.receiver.open(first, pair.sourcePeer)
        pair.sender.open(pair.receiver.seal(payload, pair.sourcePeer), pair.targetPeer)
        val second = pair.sender.seal(payload, pair.targetPeer)
        // Without the session the frame needs, as before its handshake arrived.
        val stranger =
            Receiver(this, pair.copy(receiver = sampleMessageProtectionPair(DefaultCryptoProvider()).receiver))

        assertIs<InboundHandleResult.Deferred>(stranger.receive(second, pair.sourcePeer))
        assertFalse(stranger.packets.wasOpened(PassthroughFakeEnvelopeProtectionService().hop.contentId(second)))
        assertIs<InboundHandleResult.Deferred>(stranger.receive(second, relay))

        assertIs<InboundHandleResult.Success>(receiver.receive(second, pair.sourcePeer))
        assertEquals(1, receiver.delivered.size)
    }
}
