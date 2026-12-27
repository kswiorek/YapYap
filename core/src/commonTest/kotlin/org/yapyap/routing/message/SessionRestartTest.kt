package org.yapyap.routing.message

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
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
import org.yapyap.routing.router.FakeMessageProtection
import org.yapyap.routing.router.InboundHandleResult
import org.yapyap.routing.router.KernelHarness
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores

/** The peer has to hear from us before it can use the session we started anew with it. */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionRestartTest {
    private val localDevice = PeerId("restart-local-device")
    private val remoteDevice = PeerId("restart-remote-device")

    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    private val local = KernelHarness(
        FakeIdentities(
            localDevice,
            devices = mapOf(AccountId("restart-remote-account") to listOf(remoteDevice)),
            torEndpoints = mapOf(remoteDevice to TorEndpoint("restart-remote.onion", 80)),
        ),
        stores,
    )
    private val remote = KernelHarness(FakeIdentities(remoteDevice), stores)

    private suspend fun TestScope.restartSessionWith(peer: PeerId) {
        val service = local.messageService(syncProvider = RecordingSyncPayloadProvider())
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
        val handler = MessageInboundHandler(local.ctx, MutableSharedFlow(), NoInbound, stores.deduplicator)

        val result = handler.handle(remote.messenger.buildEnvelope(localDevice, SessionRestartPayload(), 90.seconds))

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
