package org.yapyap.routing.message

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessagePayload
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.routing.router.InboundHandleResult
import org.yapyap.routing.router.KernelHarness
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds

@OptIn(ExperimentalCoroutinesApi::class)
class SyncHandlerTest {

    private val localDevice = PeerId("handler-local-device")
    private val remoteDevice = PeerId("handler-remote-device")
    private val remoteAccount = AccountId("handler-remote-account")
    private val localAccount = AccountId("handler-local-account")
    private val roomId = RoomId(Uuid.random())

    private fun textMsg(): DagPayload.Text =
        DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDevice,
            authorSignature = byteArrayOf(1),
            prevIds = emptyList(),
            createdAt = epochSeconds(0L),
            text = "m",
        )

    private fun syncRequest(): SyncPayload.Request =
        SyncPayload.Request(
            roomId = roomId,
            syncId = SyncId(Uuid.random()),
            missingIds = emptyList(),
            knownIds = emptyList(),
        )

    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    private val local = KernelHarness(
        FakeIdentities(
            localDevice,
            devices = mapOf(remoteAccount to listOf(remoteDevice)),
            torEndpoints = mapOf(remoteDevice to TorEndpoint("handler-remote.onion", 80)),
        ),
        stores,
    )
    private val remote =
        KernelHarness(FakeIdentities(remoteDevice, devices = mapOf(localAccount to listOf(localDevice))), stores)

    private fun service(provider: RecordingSyncPayloadProvider) = local.messageService(syncProvider = provider)

    @Test
    fun messagesFor_asksForTheRequestingDevicesAccount() = runTest {
        val provider = RecordingSyncPayloadProvider(messages = listOf(textMsg()))
        val svc = service(provider)

        val result = svc.onSyncRequested(syncRequest(), sourceDevice = remoteDevice)

        assertIs<InboundHandleResult.Success>(result)
        assertEquals(1, provider.requests.size)
        assertEquals(listOf(remoteAccount), provider.requesters)
    }

    @Test
    fun messagesFor_unknownDevice_isDeclinedWithoutAsking() = runTest {
        val provider = RecordingSyncPayloadProvider(messages = listOf(textMsg()))
        val svc = service(provider)

        val result = svc.onSyncRequested(syncRequest(), sourceDevice = PeerId("stranger"))

        assertEquals(
            InboundHandleResult.Rejected(PacketNackReason.DECLINED).reason,
            assertIs<InboundHandleResult.Rejected>(result).reason
        )
        assertTrue(provider.requests.isEmpty())
    }

    @Test
    fun reply_withMessages_sendsEachToSourcePeer() = runTest {
        // Responses route through the outbox; the dispatch loop must run (production runs it via router.start()).
        local.processor.runIn(backgroundScope)

        // Serve two messages: seed the provider via a fresh service call.
        val serving = service(RecordingSyncPayloadProvider(messages = listOf(textMsg(), textMsg())))
        serving.onSyncRequested(syncRequest(), remoteDevice)
        runCurrent()

        assertEquals(2, local.tor.sendsExcludingHeartbeat().size)
        assertEquals(listOf(remoteDevice, remoteDevice), local.outbox.enqueued.map { it.target })
    }

    @Test
    fun reply_withNoMessages_declinesWithoutEnqueue() = runTest {

        val result = service(RecordingSyncPayloadProvider()).onSyncRequested(syncRequest(), remoteDevice)

        assertEquals(PacketNackReason.DECLINED, assertIs<InboundHandleResult.Rejected>(result).reason)
        assertEquals(0, local.outbox.enqueued.size)
        assertEquals(0, local.tor.sends.size)
    }

    @Test
    fun inboundRequest_askingForADisposition_isNackedDeclinedWhenNotServed() = runTest {
        val svc = service(RecordingSyncPayloadProvider(messages = emptyList()))
        val inbound = MessageInboundHandler(local.ctx, MutableSharedFlow(), svc, stores.deduplicator)

        val envelope = remote.messenger.buildEnvelope(localDevice, syncRequest(), 90.seconds)
        val result = inbound.handle(envelope)

        assertEquals(PacketNackReason.DECLINED, assertIs<InboundHandleResult.Rejected>(result).reason)
    }

    @Test
    fun inboundRequest_served_isAckedAndQueuedForThePeer() = runTest {
        val served = listOf(textMsg())
        val svc = service(RecordingSyncPayloadProvider(messages = served))
        val inbound = MessageInboundHandler(local.ctx, MutableSharedFlow(), svc, stores.deduplicator)

        val envelope = remote.messenger.buildEnvelope(localDevice, syncRequest(), 90.seconds)
        val result = inbound.handle(envelope)

        assertIs<InboundHandleResult.Success>(result)
        // The reply is queued for the requesting device through the outbox.
        assertEquals(served.size, local.outbox.enqueued.size)
        assertTrue(local.outbox.enqueued.all { it.target == remoteDevice })
        // And the queued bytes decode back to the served messages.
        val decoded = local.outbox.enqueued.map {
            MessagePayload.decode(it.content) as DagPayload
        }
        assertEquals(served, decoded)
    }
}
