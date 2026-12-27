package org.yapyap.routing.message

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DefaultDagEngine
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.pipeline.DefaultInboundMessagePipeline
import org.yapyap.orchestrator.sync.DefaultRoomVisibility
import org.yapyap.orchestrator.sync.DefaultSyncCoordinator
import org.yapyap.orchestrator.sync.DefaultSyncPayloadProvider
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
import org.yapyap.testfixtures.FakeCausalHoldRepository
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.FakeIdentityResolver
import org.yapyap.testfixtures.FakeLocalConfirmation
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSignatureProvider
import org.yapyap.testfixtures.NoDirectRooms
import org.yapyap.testfixtures.RecordingMessageCarrier
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds

/**
 * End-to-end sync integration test.
 *
 * Wires the real orchestration + routing sync stack together (DagEngine, InboundMessagePipeline,
 * SyncCoordinator, MessagePullProcessor, MessageService, DefaultSyncPayloadProvider) across two
 * logical nodes (local requester + remote responder) whose recording Tor transports are relayed
 * by hand. Verifies that a missing message is actually requested over the wire and, when the
 * response is ingested back, the gap is closed and the pending sync is deleted.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncIntegrationTest {

    private val now = 10_000L

    private val localAccount = AccountId("it-local-account")
    private val remoteAccount = AccountId("it-remote-account")
    private val localDevice = PeerId("it-local-device")
    private val remoteDevice = PeerId("it-remote-device")
    private val roomId = RoomId(Uuid.random())

    private val localTime = FakeClock(epochSeconds(now))

    // ------------------------------------------------------------------
    // Local node
    // ------------------------------------------------------------------

    private val localMessageRepo = FakeMessageRepository()
    private val localCausalHold = FakeCausalHoldRepository(localMessageRepo)
    private val localRoomRepo = FakeRoomRepository(mapOf(roomId to listOf(localAccount, remoteAccount)))
    private val localIdentity = FakeIdentityResolver(localAccount, localDevice)
    private val dagEngine = DefaultDagEngine(
        messageRepository = localMessageRepo,
        causalHoldRepository = localCausalHold,
        roomRepository = localRoomRepo,
        directRooms = NoDirectRooms,
        identityReader = FakeLocalConfirmation(),
        localIdentity = localIdentity,
        signatureProvider = FakeSignatureProvider(),
        cryptoProvider = DefaultCryptoProvider(),
        clock = localTime,
    )
    /** Plays the network for the orchestrator; a sync it starts goes to the local pull processor. */
    private class PullingCarrier : RecordingMessageCarrier() {
        var onStartSync: suspend (SyncId, Instant) -> Unit = { _, _ -> }

        override suspend fun startSync(syncId: SyncId, firstAttemptAt: Instant) = onStartSync(syncId, firstAttemptAt)
    }

    private val carrier = PullingCarrier()
    private val pipeline = DefaultInboundMessagePipeline(carrier, dagEngine)
    private val pendingRepo = FakePendingSyncRepository(
        frontierOf = { room -> localMessageRepo.findRoomFrontier(room).map { it.payload.messageId } },
    )
    private val coordinator = DefaultSyncCoordinator(
        pipeline = pipeline,
        roomRepository = localRoomRepo,
        messageRepository = localMessageRepo,
        pendingSyncRepository = pendingRepo,
        messageCarrier = carrier,
        roomChanges = emptyFlow(),
        publishedJoins = emptyFlow(),
        identityChanges = emptyFlow(),
        clock = localTime,
        orchestratorConfig = MutableStateFlow(OrchestratorConfig(syncGracePeriod = Duration.ZERO)),
    )

    private fun textMsg(
        messageId: Uuid = Uuid.random(),
        prevIds: List<MessageId>,
    ): DagPayload.Text =
        DagPayload.Text(
            messageId = MessageId(messageId),
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = remoteDevice,
            authorSignature = byteArrayOf(1),
            prevIds = prevIds,
            createdAt = epochSeconds(0L),
            text = "m",
        )

    /**
     * Seeds [repo] the way the DagEngine would: row insert plus one parent edge per
     * prevId (the frontier query reads edges, not payload fields).
     */
    private suspend fun seed(
        repo: FakeMessageRepository,
        msg: DagPayload.Text,
        isOrphaned: Boolean,
        ancestryComplete: Boolean,
    ) {
        repo.insert(
            msg,
            isOrphaned = isOrphaned,
            ancestryComplete = ancestryComplete,
            verificationState = VerificationState.VERIFIED,
        )
    }

    private val localStores = TestStores()
    private val remoteStores = TestStores()

    @AfterTest
    fun close() {
        localStores.close()
        remoteStores.close()
    }

    /**
     * Both nodes running: the local pipeline, coordinator and pull processor, and the remote responder, which holds
     * [remoteMessages]. Both outboxes dispatch, as router.start() has them do.
     */
    private inner class Nodes(scope: TestScope, remoteMessages: FakeMessageRepository) {
        val local = KernelHarness(
            FakeIdentities(
                localDevice,
                devices = mapOf(remoteAccount to listOf(remoteDevice)),
                torEndpoints = mapOf(remoteDevice to TorEndpoint("it-remote.onion", 80)),
            ),
            localStores,
            clock = FakeClock(epochSeconds(now)),
        )
        val remote = KernelHarness(
            FakeIdentities(
                remoteDevice,
                devices = mapOf(localAccount to listOf(localDevice)),
                torEndpoints = mapOf(localDevice to TorEndpoint("it-local.onion", 80)),
            ),
            remoteStores,
            clock = FakeClock(epochSeconds(now)),
        )
        val remoteHandler = remote.messageService(
            syncProvider = DefaultSyncPayloadProvider(
                remoteMessages,
                FakePendingSyncRepository(),
                MutableStateFlow(OrchestratorConfig()),
                DefaultRoomVisibility(
                    remoteMessages,
                    FakeRoomRepository(
                        mapOf(roomId to listOf(localAccount, remoteAccount)),
                        mapOf(localAccount to listOf(localDevice), remoteAccount to listOf(remoteDevice)),
                    ),
                ),
            ),
        )

        init {
            val pull = local.pullProcessor(
                syncs = DefaultSyncPayloadProvider(
                    localMessageRepo,
                    pendingRepo,
                    MutableStateFlow(OrchestratorConfig()),
                    DefaultRoomVisibility(localMessageRepo, localRoomRepo),
                ),
                peerPolicy = FixedSyncPeerPolicy(nextDevice = remoteDevice),
            )
            carrier.onStartSync = { syncId, at -> pull.start(syncId, at) }
            pipeline.start(scope.backgroundScope)
            coordinator.start(scope.backgroundScope)
            pull.runIn(scope.backgroundScope)
            local.processor.runIn(scope.backgroundScope)
            remote.processor.runIn(scope.backgroundScope)
            scope.runCurrent()
        }

        fun requestsSent(): List<SyncPayload.Request> =
            local.tor.sends.map { MessagePayload.decode(it.second.content) as SyncPayload.Request }

        fun answersSent(): List<DagPayload> = remote.tor.sends.map { MessagePayload.decode(it.second.content) as DagPayload }
    }

    /**
     * Gap sync: local ingests an orphan (prev missing) -> a pending sync is created -> the retry
     * processor sends a SyncRequest -> the remote payload provider returns the missing message ->
     * it is ingested back -> gap closes and the sync is deleted.
     */
    @Test
    fun gapSync_missingMessageRequestedAndReceived_gapClosesAndSyncDeleted() = runTest {
        // Local already has the anchor message.
        val anchor = textMsg(prevIds = emptyList())
        seed(localMessageRepo, anchor, isOrphaned = false, ancestryComplete = true)

        // Remote has the full chain; local only has the anchor. msg2 is the orphan on local.
        val remoteMessageRepo = FakeMessageRepository()
        val m1 = textMsg(prevIds = listOf(anchor.messageId))
        val m2 = textMsg(prevIds = listOf(m1.messageId))
        listOf(anchor, m1, m2).forEach { seed(remoteMessageRepo, it, isOrphaned = false, ancestryComplete = true) }
        val nodes = Nodes(this, remoteMessageRepo)

        // Ingest the orphan: pipeline emits BecameOrphan -> coordinator creates a pending sync.
        carrier.incomingMessages.emit(m2)
        runCurrent()

        val sync = pendingRepo.all().single()
        assertEquals(m1.messageId, sync.targetMessageId)
        // The pull processor sends a SyncRequest to the remote device.
        assertEquals(PacketType.MESSAGE, nodes.local.tor.sends.single().second.packetType)
        val syncRequest = nodes.requestsSent().single()
        assertEquals(roomId, syncRequest.roomId)
        assertEquals(sync.syncId, syncRequest.syncId)
        assertEquals(listOf(m1.messageId), syncRequest.missingIds)
        assertEquals(listOf(anchor.messageId), syncRequest.knownIds)

        // Remote handles the request and sends the missing message back.
        // Only m1 is returned: the responder serves the target plus its ancestry,
        // and the orphan m2 is already present locally (it triggered the sync).
        nodes.remoteHandler.onSyncRequested(syncRequest, localDevice)
        runCurrent()
        val returned = nodes.answersSent()
        assertTrue(returned.any { it.messageId == m1.messageId }, "missing message m1 not returned")

        // Relay each returned message back into the local node.
        returned.forEach { carrier.incomingMessages.emit(it) }
        runCurrent()

        // Gap closed, sync deleted.
        assertTrue(pendingRepo.all().isEmpty(), "pending sync should be deleted after gap closure")
        assertTrue(localCausalHold.findByRoom(roomId).isEmpty(), "no open gaps should remain")
        assertEquals(3, localMessageRepo.byId.size)
        coordinator.stop()
    }

    /**
     * Frontier sync: a ping advertises a tip unknown locally -> one pending sync per tip ->
     * the retry processor sends a SyncRequest -> the remote returns the tip plus its ancestry
     * down to our known frontier -> they are ingested back and the sync is deleted.
     */
    @Test
    fun rangeSync_missingMessagesRequestedAndReceived_syncDeleted() = runTest {
        // Local has messages 0 and 1; remote has 0..4. Ping advertises the tip m4.
        val m0 = textMsg(prevIds = emptyList())
        val m1 = textMsg(prevIds = listOf(m0.messageId))
        listOf(m0, m1).forEach { seed(localMessageRepo, it, isOrphaned = false, ancestryComplete = true) }

        val remoteMessageRepo = FakeMessageRepository()
        val m2 = textMsg(prevIds = listOf(m1.messageId))
        val m3 = textMsg(prevIds = listOf(m2.messageId))
        val m4 = textMsg(prevIds = listOf(m3.messageId))
        listOf(m0, m1, m2, m3, m4).forEach { seed(remoteMessageRepo, it, isOrphaned = false, ancestryComplete = true) }
        val nodes = Nodes(this, remoteMessageRepo)

        // Ping triggers a frontier sync request for the unknown tip m4.
        coordinator.requestFrontierSync(roomId, listOf(m4.messageId))
        runCurrent()

        assertEquals(m4.messageId, pendingRepo.all().single().targetMessageId)
        val syncRequest = nodes.requestsSent().single()
        assertEquals(listOf(m4.messageId), syncRequest.missingIds)
        assertEquals(listOf(m1.messageId), syncRequest.knownIds)

        nodes.remoteHandler.onSyncRequested(syncRequest, localDevice)
        runCurrent()
        val returned = nodes.answersSent()
        assertEquals(3, returned.size)
        assertEquals(setOf(m2.messageId, m3.messageId, m4.messageId), returned.map { it.messageId }.toSet())

        // Whatever order they arrive in: a tip that comes first leaves a new gap until its ancestry lands.
        returned.forEach { carrier.incomingMessages.emit(it) }
        runCurrent()

        assertTrue(pendingRepo.all().isEmpty(), "pending sync should be deleted after range filled: ${pendingRepo.all()}")
        assertTrue(localCausalHold.findByRoom(roomId).isEmpty())
        assertEquals(5, localMessageRepo.byId.size)
        coordinator.stop()
    }
}
