package org.yapyap.routing.message

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.routing.message.port.ReadStateIntake
import org.yapyap.routing.router.InboundHandleResult
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.store.RelayBackup
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import org.yapyap.transport.webrtc.types.WebRtcSessionState

@OptIn(ExperimentalCoroutinesApi::class)
class ReadStateInboundTest {
    private val localDevice = PeerId("read-local-device")
    private val ownLaptop = PeerId("read-own-laptop")
    private val ownPhone = PeerId("read-own-phone")
    private val otherDevice = PeerId("read-other-device")
    /** The account the routing stack runs as. */
    private val localAccount = AccountId("local-account")
    private val otherAccount = AccountId("read-other-account")

    private val state =
        ReadStatePayload(
            listOf(ReadStatePayload.RoomTips(RoomId(Uuid.random()), listOf(MessageId(Uuid.random())), baselineKnown = true)),
        )

    private class RecordingIntake : ReadStateIntake {
        val received = mutableListOf<ReadStatePayload>()
        override suspend fun receive(state: ReadStatePayload) {
            received += state
        }
    }

    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    private val h = KernelHarness(
        FakeIdentities(
            localDevice,
            devices = mapOf(
                localAccount to listOf(localDevice, ownLaptop, ownPhone),
                otherAccount to listOf(otherDevice),
            ),
        ),
        stores,
    )

    private fun service(readStates: ReadStateIntake?) =
        h.messageService(syncProvider = RecordingSyncPayloadProvider(), readStates = readStates)

    private fun link(device: PeerId) {
        h.webRtc.simulateEnvelopeChannelOpen(device)
        h.webRtc.setSessionState(WebRtcSessionState(device, WebRtcSessionPhase.CONNECTED))
    }

    @Test
    fun handle_readStateFromAnOwnDevice_isStoredAndAcked() = runTest {
        val intake = RecordingIntake()
        val handler = MessageInboundHandler(h.ctx, MutableSharedFlow(), service(intake), stores.deduplicator)
        val sender = KernelHarness(FakeIdentities(ownLaptop), stores)

        val result = handler.handle(
            sender.messenger.buildEnvelope(localDevice, state),
        )

        assertFalse(assertIs<InboundHandleResult.Success>(result).userTraffic)
        assertEquals(listOf(state), intake.received)
    }

    @Test
    fun onReadState_fromAnotherAccountOrAnUnknownDevice_isDeclined() = runTest {
        val intake = RecordingIntake()
        for (device in listOf(otherDevice, PeerId("stranger"))) {
            val result = service(intake).onReadState(state, device)
            assertEquals(InboundHandleResult.Rejected(PacketNackReason.DECLINED), result)
        }
        assertTrue(intake.received.isEmpty())
    }

    @Test
    fun onReadState_noIntakeOnThisNode_isDeclined() = runTest {
        assertEquals(
            InboundHandleResult.Rejected(PacketNackReason.DECLINED),
            service(readStates = null).onReadState(state, ownLaptop),
        )
    }

    @Test
    fun sendReadState_linkedOnly_reachesOnlyOwnDevicesWithALink() = runTest {
        val service = service(null)
        assertFalse(service.sendReadState(state, linkedOnly = true))
        assertTrue(h.outbox.enqueued.isEmpty())

        link(ownLaptop)
        link(otherDevice)
        service.sendReadState(state, linkedOnly = true)
        assertEquals(listOf(ownLaptop), h.outbox.enqueued.map { it.target })
        assertEquals(RelayBackup.PENDING, h.outbox.row(h.outbox.enqueued.single().packetId)?.relayBackup, "relays help when it gets lost")

        assertTrue(service.sendReadState(state, linkedOnly = false))
        assertEquals(listOf(ownLaptop, ownLaptop, ownPhone), h.outbox.enqueued.map { it.target })
    }

    @Test
    fun ownDeviceLinks_reportOwnDevicesOnly() = runTest {
        val linked = async { service(null).ownDeviceLinks.first() }
        runCurrent()
        link(otherDevice)
        runCurrent()
        assertFalse(linked.isCompleted)
        link(ownPhone)
        linked.await()
    }
}
