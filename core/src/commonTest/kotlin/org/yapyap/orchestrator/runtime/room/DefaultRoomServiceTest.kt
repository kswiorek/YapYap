package org.yapyap.orchestrator.runtime.room

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.dag.RoomCreatedDraft
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.dag.VerificationStateChange
import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.routing.message.FakeInboundMessagePipeline
import org.yapyap.testfixtures.FakeDagEngine
import org.yapyap.testfixtures.FakeIdentityResolver
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultRoomServiceTest {

    private val localAccount = AccountId("local-account")
    private val roomId = RoomId(Uuid.random())
    private val rooms = FakeRoomRepository()
    private val messages = FakeMessageRepository()
    private val resolver = FakeIdentityResolver(localAccountId = localAccount, localDeviceId = PeerId("local-device"))
    private val pipeline = FakeInboundMessagePipeline()
    private val dagEngine = FakeDagEngine()
    private val service = DefaultRoomService(
        NoopRoomEventProjector, rooms, messages, pipeline, dagEngine, InMemoryIdentityStore(), resolver,
    )

    private suspend fun seed(state: VerificationState): DagPayload {
        rooms.ensureRoomExists(roomId, RoomType.TEXT_CHANNEL, "general")
        return insertNode(state)
    }

    private suspend fun insertNode(state: VerificationState): DagPayload {
        val node = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = localAccount,
            authorDeviceId = PeerId("local-device"),
            prevIds = emptyList(),
            createdAt = epochSeconds(1L),
            text = "hi",
        )
        messages.insert(node, isOrphaned = false, ancestryComplete = true, verificationState = state)
        return node
    }

    private fun TestScope.startService() {
        service.start(backgroundScope)
        runCurrent()
    }

    private fun newerContent(): Boolean = service.rooms.value.single().hasNewerContent

    @Test
    fun room_holdsAnUnsupportedNode_hasNewerContent() = runTest {
        seed(VerificationState.UNSUPPORTED)

        assertTrue(assertNotNull(service.room(roomId)).hasNewerContent)
    }

    @Test
    fun room_holdsOnlyReadableNodes_hasNoNewerContent() = runTest {
        seed(VerificationState.VERIFIED)

        assertFalse(assertNotNull(service.room(roomId)).hasNewerContent)
    }

    @Test
    fun room_unsupportedNodeInAnotherRoom_isNotCounted() = runTest {
        seed(VerificationState.VERIFIED)
        val other = RoomId(Uuid.random())
        rooms.ensureRoomExists(other, RoomType.TEXT_CHANNEL, "other")

        assertEquals(false, service.room(other)?.hasNewerContent)
    }

    @Test
    fun start_unsupportedNodeIngestedInRoom_setsHasNewerContent() = runTest {
        seed(VerificationState.VERIFIED)
        startService()
        assertFalse(newerContent())

        val node = insertNode(VerificationState.UNSUPPORTED)
        pipeline.emit(IngestResult.Inserted(node, verificationState = VerificationState.UNSUPPORTED))
        runCurrent()

        assertTrue(newerContent())
    }

    @Test
    fun start_verifiedNodeIngestedInRoom_doesNotRefreshRooms() = runTest {
        seed(VerificationState.VERIFIED)
        startService()

        // The flag would flip if the room were re-read: the ingest verdict alone says nothing changed.
        insertNode(VerificationState.UNSUPPORTED)
        val node = insertNode(VerificationState.VERIFIED)
        pipeline.emit(IngestResult.Inserted(node, verificationState = VerificationState.VERIFIED))
        runCurrent()

        assertFalse(newerContent())
    }

    @Test
    fun start_unsupportedNodeBecomesVerified_clearsHasNewerContent() = runTest {
        val node = seed(VerificationState.UNSUPPORTED)
        startService()
        assertTrue(newerContent())

        messages.updateVerificationState(node.messageId, VerificationState.VERIFIED)
        dagEngine.emit(
            VerificationStateChange(node.messageId, roomId, VerificationState.UNSUPPORTED, VerificationState.VERIFIED),
        )
        runCurrent()

        assertFalse(newerContent())
    }

    @Test
    fun start_nodeBecomesUnsupported_setsHasNewerContent() = runTest {
        val node = seed(VerificationState.PENDING)
        startService()
        assertFalse(newerContent())

        messages.updateVerificationState(node.messageId, VerificationState.UNSUPPORTED)
        dagEngine.emit(
            VerificationStateChange(node.messageId, roomId, VerificationState.PENDING, VerificationState.UNSUPPORTED),
        )
        runCurrent()

        assertTrue(newerContent())
    }

    @Test
    fun start_verdictChangeNotInvolvingUnsupported_doesNotRefreshRooms() = runTest {
        val node = seed(VerificationState.PENDING)
        startService()

        insertNode(VerificationState.UNSUPPORTED)
        dagEngine.emit(
            VerificationStateChange(node.messageId, roomId, VerificationState.PENDING, VerificationState.VERIFIED),
        )
        runCurrent()

        assertFalse(newerContent())
    }

    private object NoopRoomEventProjector : RoomEventProjector {
        override val stateChanges: Flow<RoomStateChange> = emptyFlow()
        override fun start(scope: CoroutineScope, onBootProgress: (done: Int, total: Int) -> Unit) = Unit
        override suspend fun stop() = Unit
        override suspend fun publishRoomCreated(draft: RoomCreatedDraft): RoomId = error("not used")
        override suspend fun publishMemberAdd(roomId: RoomId, targetAccountId: AccountId) = error("not used")
        override suspend fun publishMemberRemove(
            roomId: RoomId,
            targetAccountId: AccountId,
            successorAccountId: AccountId?,
        ) = error("not used")

        override suspend fun publishAddAdmin(roomId: RoomId, targetAccountId: AccountId) = error("not used")
        override suspend fun publishRemoveAdmin(roomId: RoomId, targetAccountId: AccountId) = error("not used")
        override suspend fun publishPin(roomId: RoomId, target: MessageId, op: MarkOp) = error("not used")
    }
}
