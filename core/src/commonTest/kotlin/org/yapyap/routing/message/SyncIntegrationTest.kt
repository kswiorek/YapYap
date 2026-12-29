package org.yapyap.routing.message

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DefaultDagEngine
import org.yapyap.orchestrator.pipeline.DefaultInboundMessagePipeline
import org.yapyap.orchestrator.store.PendingSync
import org.yapyap.orchestrator.sync.DefaultRoomVisibility
import org.yapyap.orchestrator.sync.DefaultSyncCoordinator
import org.yapyap.orchestrator.sync.DefaultSyncPayloadProvider
import org.yapyap.persistence.ChatWorld
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessagePayload
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.routing.router.KernelHarness
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.FakeLocalConfirmation
import org.yapyap.testfixtures.FakeSignatureProvider
import org.yapyap.testfixtures.NoDerivedRooms
import org.yapyap.testfixtures.RecordingMessageCarrier
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * End-to-end sync integration test.
 *
 * Wires the real orchestration + routing sync stack together (DagEngine, InboundMessagePipeline,
 * SyncCoordinator, MessagePullProcessor, MessageService, DefaultSyncPayloadProvider) across two
 * logical nodes (local requester + remote responder), each on its own stores, whose recording Tor transports are
 * relayed by hand. Verifies that a missing message is actually requested over the wire and, when the
 * response is ingested back, the gap is closed and the pending sync is deleted.
 */
class SyncIntegrationTest {

    private val localAccount = AccountId("it-local-account")
    private val remoteAccount = AccountId("it-remote-account")
    private val localDevice = PeerId("it-local-device")
    private val remoteDevice = PeerId("it-remote-device")

    /**
     * Gap sync: local ingests an orphan (prev missing) -> a pending sync is created -> the retry
     * processor sends a SyncRequest -> the remote payload provider returns the missing message ->
     * it is ingested back -> gap closes and the sync is deleted.
     */
    @Test
    fun gapSync_missingMessageRequestedAndReceived_gapClosesAndSyncDeleted() = syncTest {
        // Remote has the full chain; local only has the anchor. msg2 is the orphan on local.
        val anchor = message()
        val m1 = message(anchor)
        val m2 = message(m1)
        local.store(anchor)
        remote.store(anchor, m1, m2)

        // Ingest the orphan: pipeline emits BecameOrphan -> coordinator creates a pending sync.
        receive(m2)
        val sync = pendingSync()
        assertEquals(m1.messageId, sync.targetMessageId)

        // The retry processor sends a SyncRequest to the remote device.
        val sent = localStack.tor.sends.single().second
        assertEquals(PacketType.MESSAGE, sent.packetType)
        val syncRequest = MessagePayload.decode(sent.content) as SyncPayload.Request
        assertEquals(local.room, syncRequest.roomId)
        assertEquals(sync.syncId, syncRequest.syncId)
        assertEquals(listOf(m1.messageId), syncRequest.missingIds)
        assertEquals(listOf(anchor.messageId), syncRequest.knownIds)

        // Remote handles the request and sends the missing message back.
        // Only m1 is returned: the responder serves the target plus its ancestry,
        // and the orphan m2 is already present locally (it triggered the sync).
        val returned = serve(syncRequest)
        assertTrue(returned.any { it.messageId == m1.messageId }, "missing message m1 not returned")

        // Relay each returned message back into the local node.
        returned.forEach { receive(it) }

        assertEquals(0, pendingSyncCount(), "pending sync should be deleted after gap closure")
        assertTrue(local.causalHolds.findByRoom(local.room).isEmpty(), "no open gaps should remain")
        assertEquals(3, storedCount())
    }

    /**
     * Frontier sync: a ping advertises a tip unknown locally -> one pending sync per tip ->
     * the retry processor sends a SyncRequest -> the remote returns the tip plus its ancestry
     * down to our known frontier -> they are ingested back and the sync is deleted.
     */
    @Test
    fun rangeSync_missingMessagesRequestedAndReceived_syncDeleted() = syncTest {
        // Local has messages 0 and 1; remote has 0..4. Ping advertises the tip m4.
        val m0 = message()
        val m1 = message(m0)
        val m2 = message(m1)
        val m3 = message(m2)
        val m4 = message(m3)
        local.store(m0, m1)
        remote.store(m0, m1, m2, m3, m4)

        ping(m4.messageId)
        assertEquals(m4.messageId, pendingSync().targetMessageId)

        val syncRequest = MessagePayload.decode(localStack.tor.sends.single().second.content) as SyncPayload.Request
        assertEquals(listOf(m4.messageId), syncRequest.missingIds)
        assertEquals(listOf(m1.messageId), syncRequest.knownIds)

        val returned = serve(syncRequest)
        assertEquals(3, returned.size)
        assertTrue(returned.any { it.messageId == m2.messageId })
        assertTrue(returned.any { it.messageId == m3.messageId })
        assertTrue(returned.any { it.messageId == m4.messageId })

        returned.forEach { receive(it) }

        assertEquals(0, pendingSyncCount(), "pending sync should be deleted after range filled")
        assertTrue(local.causalHolds.findByRoom(local.room).isEmpty())
        assertEquals(5, storedCount())
    }

    private fun syncTest(body: suspend TwoNodes.() -> Unit) = runTest {
        val nodes = TwoNodes(this)
        try {
            nodes.start()
            nodes.body()
        } finally {
            nodes.close()
        }
    }

    /** The requester and the responder, everything running on [test]'s scheduler. */
    private inner class TwoNodes(private val test: TestScope) {
        private val roomId = RoomId(Uuid.random())
        private val clock = FakeClock(epochSeconds(10_000L))
        private val localStores = TestStores(clock)
        private val remoteStores = TestStores(clock)
        val local = ChatWorld(roomId, localStores)
        val remote = ChatWorld(roomId, remoteStores)
        val localStack = kernel(localStores, localDevice, remoteAccount, remoteDevice)
        private val remoteStack = kernel(remoteStores, remoteDevice, localAccount, localDevice)

        private lateinit var retryProcessor: MessagePullProcessor
        private val carrier = object : RecordingMessageCarrier() {
            override suspend fun startSync(syncId: SyncId, firstAttemptAt: Instant) =
                retryProcessor.start(syncId, firstAttemptAt)
        }
        private val engine = DefaultDagEngine(
            messageRepository = local.messages,
            causalHoldRepository = local.causalHolds,
            roomRepository = local.rooms,
            derivedRooms = NoDerivedRooms,
            identityReader = FakeLocalConfirmation(),
            localIdentity = FakeIdentities(localDeviceId = localDevice, localAccountId = localAccount),
            signatureProvider = FakeSignatureProvider(),
            cryptoProvider = DefaultCryptoProvider(),
            clock = clock,
        )
        private val pipeline = DefaultInboundMessagePipeline(carrier, engine)
        private val coordinator = DefaultSyncCoordinator(
            pipeline = pipeline,
            roomRepository = local.rooms,
            messageRepository = local.messages,
            pendingSyncRepository = local.pendingSyncs,
            messageCarrier = carrier,
            roomChanges = emptyFlow(),
            publishedJoins = emptyFlow(),
            identityChanges = emptyFlow(),
            clock = clock,
            orchestratorConfig = MutableStateFlow(OrchestratorConfig(syncGracePeriod = Duration.ZERO)),
        )
        private val responder = remoteStack.messageService(syncProvider = payloads(remote))

        suspend fun start() {
            for (world in listOf(local, remote)) {
                world.join(localAccount)
                world.join(remoteAccount)
            }
            retryProcessor = localStack.pullProcessor(
                syncs = payloads(local),
                peerPolicy = FixedSyncPeerPolicy(nextDevice = remoteDevice),
            )
            pipeline.start(test.backgroundScope)
            coordinator.start(test.backgroundScope)
            retryProcessor.runIn(test.backgroundScope)
            // Requests and responses go out through the outboxes (production runs them via router.start()).
            localStack.processor.runIn(test.backgroundScope)
            remoteStack.processor.runIn(test.backgroundScope)
            test.runCurrent()
        }

        suspend fun close() {
            coordinator.stop()
            local.close()
            remote.close()
        }

        fun message(vararg parents: DagPayload.Text): DagPayload.Text =
            local.text(remoteAccount, parents.map { it.messageId })

        fun receive(payload: DagPayload) {
            assertTrue(carrier.incomingMessages.tryEmit(payload))
            test.runCurrent()
        }

        suspend fun ping(tip: MessageId) {
            coordinator.requestFrontierSync(local.room, listOf(tip))
            test.runCurrent()
        }

        /** What the responder sends back for [request]. */
        suspend fun serve(request: SyncPayload.Request): List<DagPayload> {
            responder.onSyncRequested(request, localDevice)
            test.runCurrent()
            return remoteStack.tor.sends.map { (_, envelope) -> MessagePayload.decode(envelope.content) as DagPayload }
        }

        suspend fun pendingSync(): PendingSync {
            val id = local.pendingSyncs.allSyncIds().single()
            val target = local.rows("SELECT target_message_id FROM pending_syncs", 1).single()
            return assertNotNull(local.pendingSyncs.findSyncByTarget(local.room, MessageId(Uuid.parse(target))))
                .also { assertEquals(id, it.syncId) }
        }

        fun pendingSyncCount(): Long = local.number("SELECT count(*) FROM pending_syncs")

        fun storedCount(): Long = local.number("SELECT count(*) FROM messages")

        private fun kernel(stores: TestStores, device: PeerId, peerAccount: AccountId, peerDevice: PeerId) = KernelHarness(
            FakeIdentities(
                localDeviceId = device,
                devices = mapOf(peerAccount to listOf(peerDevice)),
                torEndpoints = mapOf(peerDevice to TorEndpoint("${peerDevice.id}.onion", 80)),
            ),
            stores,
            clock = clock,
        )

        private fun payloads(world: ChatWorld) = DefaultSyncPayloadProvider(
            world.messages,
            world.pendingSyncs,
            MutableStateFlow(OrchestratorConfig()),
            DefaultRoomVisibility(world.messages, world.rooms),
        )
    }
}
