package org.yapyap.routing.inbound

import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.ShownStatus
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.call.CallPresenceInbound
import org.yapyap.routing.message.MessageInbound
import org.yapyap.routing.own.OwnDeviceInbound
import org.yapyap.routing.presence.ShownStatusInbound
import org.yapyap.routing.push.WakeAnswer
import org.yapyap.routing.router.InboundHandleResult
import org.yapyap.testfixtures.FakePushGatewayService
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Instant
import kotlin.uuid.Uuid

class SystemInboundHandlerTest {

    private val source = PeerId("systempushsource")
    private val gatewayDevice = PeerId("systempushgateway")
    private val phone = PeerId("systempushphone")

    private object UnusedMessages : MessageInbound {
        override suspend fun onTyping(source: PeerId, roomId: RoomId, intervalMillis: Int) = error("not used")

        override suspend fun onSpaceOffer(offer: SpaceOfferPayload.Offer, sourceDevice: PeerId): InboundHandleResult =
            error("not used")

        override suspend fun onReadState(state: ReadStatePayload, sourceDevice: PeerId): InboundHandleResult = error("not used")

        override suspend fun onRelayCopy(forward: BinaryEnvelope): InboundHandleResult = error("not used")

        override suspend fun onSyncRequested(request: SyncPayload.Request, sourceDevice: PeerId): InboundHandleResult =
            error("not used")
    }

    private object UnusedCalls : CallPresenceInbound {
        override suspend fun onCallPresence(source: PeerId, presence: SystemPayload.CallPresence) = error("not used")

        override suspend fun onAck(source: PeerId, packetId: Uuid) = error("not used")

        override suspend fun onLogOff(source: PeerId) = error("not used")
    }

    private object UnusedOwnDevices : OwnDeviceInbound {
        override suspend fun onOwnDeviceState(source: PeerId, state: SystemPayload.OwnDeviceState, sentAt: Instant) =
            error("not used")

        override suspend fun onOwnDeviceLogOff(source: PeerId, sentAt: Instant) = error("not used")
    }

    /** What reached the own-device service, in order. */
    private class RecordingOwnDevices : OwnDeviceInbound {
        val heard = mutableListOf<Any>()

        override suspend fun onOwnDeviceState(source: PeerId, state: SystemPayload.OwnDeviceState, sentAt: Instant) {
            heard += Triple(source, state, sentAt)
        }

        override suspend fun onOwnDeviceLogOff(source: PeerId, sentAt: Instant) {
            heard += source to sentAt
        }
    }

    /** What reached the shown-status service, in order. */
    private class RecordingShownStatuses : ShownStatusInbound {
        val heard = mutableListOf<Any>()

        override suspend fun onShownStatus(source: PeerId, status: ShownStatus, sentAt: Instant) {
            heard += Triple(source, status, sentAt)
        }

        override suspend fun onLogOff(source: PeerId, sentAt: Instant) {
            heard += source to sentAt
        }
    }

    private object IgnoringCalls : CallPresenceInbound {
        override suspend fun onCallPresence(source: PeerId, presence: SystemPayload.CallPresence) = Unit

        override suspend fun onAck(source: PeerId, packetId: Uuid) = Unit

        override suspend fun onLogOff(source: PeerId) = Unit
    }

    @Test
    fun handle_ownDeviceStateAndLogOff_reachTheOwnDeviceService() = runTest {
        val ownDevices = RecordingOwnDevices()
        val handler = SystemInboundHandler(UnusedMessages, IgnoringCalls, FakePushGatewayService(), ownDevices, RecordingShownStatuses())
        val state = SystemPayload.OwnDeviceState(active = true, declinedCalls = emptySet())

        handler.handle(systemEnvelope(state))
        handler.handle(systemEnvelope(SystemPayload.LogOff))

        assertEquals(listOf<Any>(Triple(source, state, epochSeconds(10_000L)), source to epochSeconds(10_000L)), ownDevices.heard)
    }

    @Test
    fun handle_shownStatusAndLogOff_reachTheShownStatusService() = runTest {
        val statuses = RecordingShownStatuses()
        val handler =
            SystemInboundHandler(UnusedMessages, IgnoringCalls, FakePushGatewayService(), RecordingOwnDevices(), statuses)

        handler.handle(systemEnvelope(SystemPayload.ShownStatusState(ShownStatus.AWAY)))
        handler.handle(systemEnvelope(SystemPayload.LogOff))

        val sentAt = epochSeconds(10_000L)
        assertEquals(listOf<Any>(Triple(source, ShownStatus.AWAY, sentAt), source to sentAt), statuses.heard)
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
    fun handle_pushWake_answersWithWhatThePushServiceSaid() = runTest {
        val gateway = FakePushGatewayService()
        val handler = SystemInboundHandler(UnusedMessages, UnusedCalls, gateway, UnusedOwnDevices, RecordingShownStatuses())
        val answers = mapOf(
            WakeAnswer.ACCEPTED to InboundHandleResult.Success(),
            WakeAnswer.DECLINED to InboundHandleResult.Rejected(PacketNackReason.DECLINED),
            WakeAnswer.UNAVAILABLE to InboundHandleResult.Rejected(PacketNackReason.UNAVAILABLE),
        )

        for ((answer, expected) in answers) {
            gateway.answer = { answer }
            val later = assertIs<InboundHandleResult.Later>(
                handler.handle(systemEnvelope(SystemPayload.PushWake(phone))),
            )
            assertEquals(expected, later.answer())
        }

        assertEquals(List(3) { source to phone }, gateway.forwarded)
    }
}
