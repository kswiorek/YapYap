package org.yapyap.routing.message

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.MessagePayload
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.protocol.envelopes.SessionRestartPayload
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.routing.policy.DefaultSyncPeerPolicy
import org.yapyap.routing.router.FakeMessageProtection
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

/** The peer has to hear from us before it can use the session we started anew with it. */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionRestartTest {
    private val localDevice = PeerId("restart-local-device")
    private val remoteDevice = PeerId("restart-remote-device")

    private val local = buildSyncRoutingStack(
        localDevice = testDeviceIdentity(localDevice),
        peersByAccount = mapOf(AccountId("restart-remote-account") to listOf(remoteDevice)),
        torByPeer = mutableMapOf(remoteDevice to TorEndpoint("restart-remote.onion", 80)),
    )
    private val remote = buildSyncRoutingStack(localDevice = testDeviceIdentity(remoteDevice))

    private suspend fun TestScope.restartSessionWith(peer: PeerId) {
        val service = MessageService(
            ctx = local.ctx,
            lifecycle = RouterLifecycle().apply { markStarted() },
            outboxProcessor = local.outboxProcessor,
            systemSender = local.systemSender,
            syncAttemptStore = InMemorySyncAttemptStore(),
            syncProvider = RecordingSyncPayloadProvider(),
            spaceOffers = null,
            readStates = null,
            peerPolicy = DefaultSyncPeerPolicy(local.ctx),
            maxIdlePoll = MutableStateFlow(1.seconds),
            torLinkKeeper = local.torLinkKeeper,
            webRtcLinkKeeper = local.webRtcLinkKeeper,
            frontiers = emptyFlow(),
            pushWakes = RecordingPushWakes(),
            packetDeduplicator = InMemoryPacketDeduplicator(),
        )
        service.runIn(CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)))
        assertIs<FakeMessageProtection>(local.ctx.envelopeProtections.message).sessionRestarts.emit(peer)
    }

    @Test
    fun runIn_sessionWithAPeerStartedAnew_sendsThePeerAMessage() = runTest {
        restartSessionWith(remoteDevice)

        val queued = local.outbox.enqueued.single()
        assertEquals(remoteDevice, queued.target)
        assertIs<SessionRestartPayload>(MessagePayload.decode(queued.content))
    }

    @Test
    fun runIn_sessionWithAnUnknownDevice_sendsNothing() = runTest {
        restartSessionWith(PeerId("restart-stranger"))

        assertTrue(local.outbox.enqueued.isEmpty())
    }

    @Test
    fun handle_sessionRestart_isAckedAndIsNoUserTraffic() = runTest {
        val handler = MessageInboundHandler(local.ctx, MutableSharedFlow(), NoInbound, InMemoryPacketDeduplicator())

        val result = handler.handle(remote.outboundMessenger.buildEnvelope(localDevice, SessionRestartPayload(), 90.seconds))

        assertEquals(InboundHandleResult.Success(userTraffic = false), result)
    }

    private object NoInbound : MessageInbound {
        override suspend fun onTyping(source: PeerId, roomId: RoomId, intervalMillis: Int) = error("not used")
        override suspend fun onSpaceOffer(offer: SpaceOfferPayload.Offer, sourceDevice: PeerId) = error("not used")
        override suspend fun onSyncRequested(request: SyncPayload.Request, sourceDevice: PeerId) = error("not used")
        override suspend fun onReadState(state: ReadStatePayload, sourceDevice: PeerId) = error("not used")
        override suspend fun onRelayCopy(forward: BinaryEnvelope) = error("not used")
    }
}
