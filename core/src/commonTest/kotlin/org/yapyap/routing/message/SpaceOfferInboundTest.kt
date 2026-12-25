package org.yapyap.routing.message

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.MessagePayloadFamily
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.routing.message.port.SpaceOfferIntake
import org.yapyap.routing.message.port.SpaceOfferVerdict
import org.yapyap.routing.policy.DefaultSyncPeerPolicy
import org.yapyap.routing.router.InMemoryPacketDeduplicator
import org.yapyap.routing.router.InMemorySyncAttemptStore
import org.yapyap.routing.router.InboundHandleResult
import org.yapyap.routing.router.RouterLifecycle
import org.yapyap.testfixtures.RecordingPushWakes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class SpaceOfferInboundTest {
    private val localDevice = PeerId("offer-local-device")
    private val remoteDevice = PeerId("offer-remote-device")
    private val remoteAccount = AccountId("offer-remote-account")
    private val localAccount = AccountId("offer-local-account")

    private fun offer() = SpaceOfferPayload.Offer(
        spaceId = SpaceId(RoomId(Uuid.random())),
        controlParents = listOf(MessageId(Uuid.random())),
        roomParents = emptyList(),
        candidates = listOf(remoteAccount),
        nameHint = "Club",
    )

    private val local = buildSyncRoutingStack(
        localDevice = testDeviceIdentity(localDevice),
        peersByAccount = mapOf(remoteAccount to listOf(remoteDevice)),
        torByPeer = mutableMapOf(remoteDevice to TorEndpoint("offer-remote.onion", 80)),
    )
    private val remote = buildSyncRoutingStack(
        localDevice = testDeviceIdentity(remoteDevice),
        peersByAccount = mapOf(localAccount to listOf(localDevice)),
    )

    private fun service(spaceOffers: SpaceOfferIntake?) = MessageService(
        ctx = local.ctx,
        lifecycle = RouterLifecycle().apply { markStarted() },
        outboxProcessor = local.outboxProcessor,
        systemSender = local.systemSender,
        syncAttemptStore = InMemorySyncAttemptStore(),
        syncProvider = RecordingSyncPayloadProvider(),
        spaceOffers = spaceOffers,
        readStates = null,
        peerPolicy = DefaultSyncPeerPolicy(local.ctx),
        maxIdlePoll = MutableStateFlow(1.seconds),
        torLinkKeeper = local.torLinkKeeper,
        webRtcLinkKeeper = local.webRtcLinkKeeper,
        frontiers = emptyFlow(),
        pushWakes = RecordingPushWakes(),
        packetDeduplicator = InMemoryPacketDeduplicator(),
    )

    private class RecordingMessageInbound : MessageInbound {
        val offers = mutableListOf<Pair<SpaceOfferPayload.Offer, PeerId>>()

        override suspend fun onTyping(source: PeerId, roomId: RoomId, intervalMillis: Int) = Unit

        override suspend fun onSpaceOffer(offer: SpaceOfferPayload.Offer, sourceDevice: PeerId): InboundHandleResult {
            offers += offer to sourceDevice
            return InboundHandleResult.Success()
        }

        override suspend fun onSyncRequested(request: SyncPayload.Request, sourceDevice: PeerId): InboundHandleResult =
            error("not used")
        override suspend fun onReadState(state: ReadStatePayload, sourceDevice: PeerId): InboundHandleResult = error("not used")

        override suspend fun onRelayCopy(forward: BinaryEnvelope): InboundHandleResult = error("not used")
    }

    @Test
    fun handle_offer_dispatchesToOnSpaceOfferAndAcks() = runTest {
        val inbound = RecordingMessageInbound()
        val handler = MessageInboundHandler(local.ctx, MutableSharedFlow(), inbound, InMemoryPacketDeduplicator())
        val sent = offer()

        val result = handler.handle(remote.outboundMessenger.buildEnvelope(localDevice, sent, 90.seconds))

        assertIs<InboundHandleResult.Success>(result)
        assertEquals(listOf(sent to remoteDevice), inbound.offers)
    }

    @Test
    fun handle_unknownOfferType_isAckedAndDropped() = runTest {
        val inbound = RecordingMessageInbound()
        val handler = MessageInboundHandler(local.ctx, MutableSharedFlow(), inbound, InMemoryPacketDeduplicator())
        val unknown = SpaceOfferPayload.Unknown(byteArrayOf(MessagePayloadFamily.SPACE_OFFER.wireValue, 99, 5))

        val result = handler.handle(remote.outboundMessenger.buildEnvelope(localDevice, unknown, 90.seconds))

        assertIs<InboundHandleResult.Success>(result)
        assertTrue(inbound.offers.isEmpty())
    }

    private class RecordingSpaceOfferIntake(var verdict: SpaceOfferVerdict) : SpaceOfferIntake {
        val received = mutableListOf<Pair<SpaceOfferPayload.Offer, AccountId>>()

        override suspend fun receive(offer: SpaceOfferPayload.Offer, fromAccount: AccountId): SpaceOfferVerdict {
            received += offer to fromAccount
            return verdict
        }
    }

    @Test
    fun onSpaceOffer_processed_handsOfferWithItsAccountToIntakeAndAcks() = runTest {
        val intake = RecordingSpaceOfferIntake(SpaceOfferVerdict.Processed)
        val sent = offer()

        val result = service(intake).onSpaceOffer(sent, remoteDevice)

        assertIs<InboundHandleResult.Success>(result)
        assertEquals(listOf(sent to remoteAccount), intake.received)
    }

    @Test
    fun onSpaceOffer_intakeNotReady_defersSilently() = runTest {
        val intake = RecordingSpaceOfferIntake(SpaceOfferVerdict.NotReady)

        val result = service(intake).onSpaceOffer(offer(), remoteDevice)

        assertIs<InboundHandleResult.Deferred>(result)
    }

    @Test
    fun onSpaceOffer_noIntakeOnThisNode_declines() = runTest {
        val result = service(spaceOffers = null).onSpaceOffer(offer(), remoteDevice)

        assertEquals(InboundHandleResult.Rejected(PacketNackReason.DECLINED), result)
    }

    @Test
    fun onSpaceOffer_unknownDevice_isAckedAndNotHandedToIntake() = runTest {
        val intake = RecordingSpaceOfferIntake(SpaceOfferVerdict.Processed)

        val result = service(intake).onSpaceOffer(offer(), PeerId("stranger"))

        assertIs<InboundHandleResult.Success>(result)
        assertTrue(intake.received.isEmpty())
    }

    @Test
    fun sendSpaceOffer_queuesForEveryDeviceOfTheTarget() = runTest {
        val service = remoteService()
        val loopJob = remote.outboxProcessor.runIn(this)
        try {
            val report = service.sendSpaceOffer(localAccount, offer())

            assertEquals(1, report.devicesTotal)
            assertEquals(1, remote.outbox.enqueued.size)
            assertEquals(localDevice, remote.outbox.enqueued.single().target)
        } finally {
            loopJob.cancel()
        }
    }

    private fun remoteService() = MessageService(
        ctx = remote.ctx,
        lifecycle = RouterLifecycle().apply { markStarted() },
        outboxProcessor = remote.outboxProcessor,
        systemSender = remote.systemSender,
        syncAttemptStore = InMemorySyncAttemptStore(),
        syncProvider = RecordingSyncPayloadProvider(),
        spaceOffers = null,
        readStates = null,
        peerPolicy = DefaultSyncPeerPolicy(remote.ctx),
        maxIdlePoll = MutableStateFlow(1.seconds),
        torLinkKeeper = remote.torLinkKeeper,
        webRtcLinkKeeper = remote.webRtcLinkKeeper,
        frontiers = emptyFlow(),
        pushWakes = RecordingPushWakes(),
        packetDeduplicator = InMemoryPacketDeduplicator(),
    )
}

