package org.yapyap.routing.message

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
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
import org.yapyap.routing.policy.DefaultSyncPeerPolicy
import org.yapyap.routing.router.InMemoryPacketDeduplicator
import org.yapyap.routing.router.InMemorySyncAttemptStore
import org.yapyap.routing.router.InboundHandleResult
import org.yapyap.routing.router.RouterLifecycle
import org.yapyap.routing.store.RelayBackup
import org.yapyap.testfixtures.RecordingPushWakes
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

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

    private val stack = buildSyncRoutingStack(
        localDevice = testDeviceIdentity(localDevice),
        peersByAccount = mapOf(
            localAccount to listOf(localDevice, ownLaptop, ownPhone),
            otherAccount to listOf(otherDevice),
        ),
    )

    private fun service(readStates: ReadStateIntake?) = MessageService(
        ctx = stack.ctx,
        lifecycle = RouterLifecycle().apply { markStarted() },
        outboxProcessor = stack.outboxProcessor,
        systemSender = stack.systemSender,
        syncAttemptStore = InMemorySyncAttemptStore(),
        syncProvider = RecordingSyncPayloadProvider(),
        spaceOffers = null,
        readStates = readStates,
        peerPolicy = DefaultSyncPeerPolicy(stack.ctx),
        maxIdlePoll = MutableStateFlow(1.seconds),
        torLinkKeeper = stack.torLinkKeeper,
        webRtcLinkKeeper = stack.webRtcLinkKeeper,
        frontiers = emptyFlow(),
        pushWakes = RecordingPushWakes(),
        packetDeduplicator = InMemoryPacketDeduplicator(),
    )

    private fun link(device: PeerId) {
        stack.webRtc.simulateEnvelopeChannelOpen(device)
        stack.webRtc.setSessionState(WebRtcSessionState(device, WebRtcSessionPhase.CONNECTED))
    }

    @Test
    fun handle_readStateFromAnOwnDevice_isStoredAndAcked() = runTest {
        val intake = RecordingIntake()
        val handler =
            MessageInboundHandler(stack.ctx, MutableSharedFlow(), service(intake), InMemoryPacketDeduplicator())

        val result = handler.handle(
            buildSyncRoutingStack(testDeviceIdentity(ownLaptop)).outboundMessenger.buildEnvelope(localDevice, state),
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
        assertTrue(stack.outbox.enqueued.isEmpty())

        link(ownLaptop)
        link(otherDevice)
        service.sendReadState(state, linkedOnly = true)
        assertEquals(listOf(ownLaptop), stack.outbox.enqueued.map { it.target })
        assertEquals(RelayBackup.PENDING, stack.outbox.relayBackupOf(stack.outbox.enqueued.single().packetId), "relays help when it gets lost")

        assertTrue(service.sendReadState(state, linkedOnly = false))
        assertEquals(listOf(ownLaptop, ownLaptop, ownPhone), stack.outbox.enqueued.map { it.target })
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
