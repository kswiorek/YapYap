package org.yapyap.orchestrator.runtime.room

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.dag.VerificationStateChange
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.orchestrator.store.SpaceCatalog
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.routing.message.FakeInboundMessagePipeline
import org.yapyap.testfixtures.FakeDagEngine
import org.yapyap.testfixtures.FakeIdentityResolver
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSpaceRepository
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.NoopRoomEventProjector
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
    private val spaceRepository = FakeSpaceRepository()
    private val service = DefaultRoomService(
        NoopRoomEventProjector(), rooms, messages, pipeline, dagEngine, InMemoryIdentityStore(), resolver,
        SpaceViewReader(rooms, spaceRepository, DefaultCryptoProvider()),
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

    private val spaceId = SpaceId(RoomId(Uuid.random()))

    private suspend fun commit(room: RoomId, type: RoomType, space: SpaceId?, memberBits: Set<AccessBit> = emptySet()) =
        rooms.commitFold(
            roomId = room,
            name = "committed",
            type = type,
            spaceId = space,
            settings = RoomSettings.STANDALONE,
            members = listOf(
                RoomMember(
                    localAccount,
                    RoomMemberRole.MEMBER,
                    RoomMemberStatus.ACTIVE,
                    accessBits = memberBits
                )
            ),
            boundaries = emptyMap(),
        )

    private val spaceOwner = AccountId("space-owner")

    /** A room that belongs to [spaceId] by the link rule: committed control room, catalog entry, owner of the space. */
    private suspend fun commitLinked(room: RoomId, type: RoomType) {
        rooms.commitFold(
            roomId = spaceId.roomId,
            name = "space",
            type = RoomType.SPACE_CONTROL,
            spaceId = null,
            settings = RoomSettings.STANDALONE,
            members = listOf(RoomMember(spaceOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE)),
            boundaries = emptyMap(),
        )
        spaceRepository.catalogs[spaceId] = SpaceCatalog(
            links = mapOf(room to type),
            access = emptyMap(),
            archivedRooms = emptySet(),
            formerOwners = emptySet(),
            roles = emptyList(),
            assignments = emptyMap(),
        )
        rooms.commitFold(
            roomId = room,
            name = "linked",
            type = type,
            spaceId = spaceId,
            settings = RoomSettings.STANDALONE,
            members = listOf(
                RoomMember(spaceOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
                RoomMember(
                    localAccount,
                    RoomMemberRole.MEMBER,
                    RoomMemberStatus.ACTIVE,
                    accessBits = setOf(AccessBit.READ)
                ),
            ),
            boundaries = emptyMap(),
        )
    }

    @Test
    fun start_linkedSpaceRoomAndControlRoom_areNotListed() = runTest {
        val standalone = RoomId(Uuid.random())
        val linked = RoomId(Uuid.random())
        commit(standalone, RoomType.TEXT_CHANNEL, null)
        commitLinked(linked, RoomType.TEXT_CHANNEL)

        startService()

        assertEquals(listOf(standalone), service.rooms.value.map { it.roomId })
    }

    @Test
    fun start_roomClaimingAKnownSpaceWithoutTheLink_isListedAsStandalone() = runTest {
        val linked = RoomId(Uuid.random())
        val claiming = RoomId(Uuid.random())
        commitLinked(linked, RoomType.TEXT_CHANNEL)
        commit(claiming, RoomType.TEXT_CHANNEL, spaceId)

        startService()

        assertEquals(listOf(claiming), service.rooms.value.map { it.roomId })
    }

    @Test
    fun start_roomOfASpaceWhoseControlIsNotHeld_isNotListed() = runTest {
        commit(RoomId(Uuid.random()), RoomType.TEXT_CHANNEL, spaceId)

        startService()

        assertTrue(service.rooms.value.isEmpty())
    }

    @Test
    fun room_spaceRoom_isStillReturnedWithTheLocalEffectiveBits() = runTest {
        val spaceRoom = RoomId(Uuid.random())
        val bits = setOf(AccessBit.READ, AccessBit.WRITE)
        commit(spaceRoom, RoomType.VOICE_CHANNEL, spaceId, bits)

        assertEquals(bits, assertNotNull(service.room(spaceRoom)).accessBits)
    }

    @Test
    fun room_controlRoom_isNull() = runTest {
        commit(spaceId.roomId, RoomType.SPACE_CONTROL, null)

        assertNull(service.room(spaceId.roomId))
    }

    @Test
    fun room_notAMember_hasNoBits() = runTest {
        rooms.ensureRoomExists(roomId, RoomType.TEXT_CHANNEL, "general")

        assertEquals(emptySet(), assertNotNull(service.room(roomId)).accessBits)
    }

    @Test
    fun leaveRoom_linkedSpaceRoom_isRefusedSpaceRoom() = runTest {
        val spaceRoom = RoomId(Uuid.random())
        commitLinked(spaceRoom, RoomType.TEXT_CHANNEL)

        val outcome = service.leaveRoom(spaceRoom)

        assertEquals(RoomEventOutcome.Refused(RoomEventRefusal.SpaceRoom), outcome)
    }

    @Test
    fun leaveRoom_roomClaimingASpaceWithoutTheLink_reachesThePublish() = runTest {
        val claiming = RoomId(Uuid.random())
        commit(claiming, RoomType.TEXT_CHANNEL, spaceId, setOf(AccessBit.READ))

        // The projector double refuses every publish: reaching it means the link rule let the leave through.
        assertFailsWith<IllegalStateException> { service.leaveRoom(claiming) }
    }
}
