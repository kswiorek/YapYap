package org.yapyap.routing.message

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.MutableSharedFlow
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
import org.yapyap.routing.router.InboundHandleResult
import org.yapyap.routing.router.KernelHarness
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores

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

    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    private val local = KernelHarness(
        FakeIdentities(
            localDevice,
            devices = mapOf(remoteAccount to listOf(remoteDevice)),
            torEndpoints = mapOf(remoteDevice to TorEndpoint("offer-remote.onion", 80)),
        ),
        stores,
    )
    private val remote =
        KernelHarness(FakeIdentities(remoteDevice, devices = mapOf(localAccount to listOf(localDevice))), stores)

    private fun service(spaceOffers: SpaceOfferIntake?) =
        local.messageService(syncProvider = RecordingSyncPayloadProvider(), spaceOffers = spaceOffers)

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
        val handler = MessageInboundHandler(local.ctx, MutableSharedFlow(), inbound, stores.deduplicator)
        val sent = offer()

        val result = handler.handle(remote.messenger.buildEnvelope(localDevice, sent, 90.seconds))

        assertIs<InboundHandleResult.Success>(result)
        assertEquals(listOf(sent to remoteDevice), inbound.offers)
    }

    @Test
    fun handle_unknownOfferType_isAckedAndDropped() = runTest {
        val inbound = RecordingMessageInbound()
        val handler = MessageInboundHandler(local.ctx, MutableSharedFlow(), inbound, stores.deduplicator)
        val unknown = SpaceOfferPayload.Unknown(byteArrayOf(MessagePayloadFamily.SPACE_OFFER.wireValue, 99, 5))

        val result = handler.handle(remote.messenger.buildEnvelope(localDevice, unknown, 90.seconds))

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
        val service = remote.messageService(syncProvider = RecordingSyncPayloadProvider())
        remote.processor.runIn(backgroundScope)

        val report = service.sendSpaceOffer(localAccount, offer())

        assertEquals(1, report.devicesTotal)
        assertEquals(listOf(localDevice), remote.outbox.enqueued.map { it.target })
    }
}
