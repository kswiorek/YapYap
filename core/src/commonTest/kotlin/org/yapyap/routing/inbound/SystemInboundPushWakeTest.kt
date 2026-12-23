package org.yapyap.routing.inbound

import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.PushWakeUrgency
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.call.CallPresenceInbound
import org.yapyap.routing.message.MessageInbound
import org.yapyap.routing.router.InboundHandleResult
import org.yapyap.testfixtures.RecordingPushGatewayService
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.uuid.Uuid

class SystemInboundPushWakeTest {

    private val source = PeerId("systempushsource")
    private val gatewayDevice = PeerId("systempushgateway")
    private val phone = PeerId("systempushphone")

    private object UnusedMessages : MessageInbound {
        override suspend fun onTyping(source: PeerId, roomId: RoomId, intervalMillis: Int) = error("not used")

        override suspend fun onSpaceOffer(offer: SpaceOfferPayload.Offer, sourceDevice: PeerId): InboundHandleResult =
            error("not used")

        override suspend fun onRelayCopy(forward: BinaryEnvelope): InboundHandleResult = error("not used")

        override suspend fun onSyncRequested(request: SyncPayload.Request, sourceDevice: PeerId): InboundHandleResult =
            error("not used")
    }

    private object UnusedCalls : CallPresenceInbound {
        override suspend fun onCallPresence(source: PeerId, presence: SystemPayload.CallPresence) = error("not used")

        override suspend fun onLogOff(source: PeerId) = error("not used")
    }

    private fun systemEnvelope(payload: SystemPayload): BinaryEnvelope = BinaryEnvelope(
        packetId = Uuid.random(),
        packetType = PacketType.SYSTEM,
        dispositionRequested = false,
        createdAt = epochSeconds(10_000L),
        expiresAt = epochSeconds(10_060L),
        source = source,
        target = gatewayDevice,
        routingHeader = payload.encode(),
        content = byteArrayOf(),
        signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
    )

    @Test
    fun handle_pushWake_handsItToThisDevicesGatewayWithItsSource() = runTest {
        val gateway = RecordingPushGatewayService()
        val handler = SystemInboundHandler(UnusedMessages, UnusedCalls, gateway)
        val wake = SystemPayload.PushWake(targetDeviceId = phone, urgency = PushWakeUrgency.CALL)

        val result = handler.handle(systemEnvelope(wake))

        assertIs<InboundHandleResult.Success>(result)
        assertEquals(listOf(source to wake), gateway.wakes)
    }
}
