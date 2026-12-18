package org.yapyap.orchestrator.runtime.room

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.dag.DefaultDirectRooms
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.dag.RoomIds
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.dag.VerificationStateChange
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.MetadataSubjectKind
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.orchestrator.store.MetadataRepository
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.orchestrator.store.SpaceCatalog
import org.yapyap.orchestrator.store.SpaceRepository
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
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.routing.message.FakeInboundMessagePipeline
import org.yapyap.testfixtures.FakeDagEngine
import org.yapyap.testfixtures.FakeIdentityResolver
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeMetadataRepository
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
    private val countingRooms = MemberReadCounter(rooms)
    private val messages = FakeMessageRepository()
    private val resolver = FakeIdentityResolver(localAccountId = localAccount, localDeviceId = PeerId("local-device"))
    private val pipeline = FakeInboundMessagePipeline()
    private val dagEngine = FakeDagEngine()
    private val spaceRepository = FakeSpaceRepository()
    private val countingSpaces = CatalogReadCounter(spaceRepository)
    private val metadata = FakeMetadataRepository()
    private val countingMetadata = MetadataReadCounter(metadata)
    private val changes = MutableSharedFlow<RoomStateChange>(extraBufferCapacity = 8)
    private val projector = object : NoopRoomEventProjector() {
        override val stateChanges: Flow<RoomStateChange> = changes
    }
    private val identities = InMemoryIdentityStore()
    private val directRooms = DefaultDirectRooms(identities, resolver, DefaultCryptoProvider())
    private val service = DefaultRoomService(
        projector, countingRooms, messages, pipeline, dagEngine, identities, resolver,
        SpaceViewReader(countingRooms, countingSpaces, DefaultCryptoProvider()), countingMetadata, directRooms,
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
            VerificationStateChange(node.messageId, roomId, VerificationState.PENDING, VerificationState.REJECTED),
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
    private suspend fun commitLinked(
        room: RoomId,
        type: RoomType,
        spaceSettings: RoomSettings = RoomSettings.STANDALONE,
        localStatus: RoomMemberStatus = RoomMemberStatus.ACTIVE,
    ) {
        rooms.commitFold(
            roomId = spaceId.roomId,
            name = "space",
            type = RoomType.SPACE_CONTROL,
            spaceId = null,
            settings = spaceSettings,
            members = listOf(RoomMember(spaceOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE)),
            boundaries = emptyMap(),
        )
        spaceRepository.catalogs[spaceId] = SpaceCatalog(
            links = spaceRepository.catalogs[spaceId]?.links.orEmpty() + (room to type),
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
                RoomMember(localAccount, RoomMemberRole.MEMBER, localStatus, accessBits = setOf(AccessBit.READ)),
            ),
            boundaries = emptyMap(),
        )
    }

    @Test
    fun start_linkedRoomTheLocalAccountIsActiveIn_isListedWithItsSpaceId() = runTest {
        val standalone = RoomId(Uuid.random())
        val linked = RoomId(Uuid.random())
        commit(standalone, RoomType.TEXT_CHANNEL, null)
        commitLinked(linked, RoomType.TEXT_CHANNEL)

        startService()

        assertEquals(
            mapOf(standalone to null, linked to spaceId),
            service.rooms.value.associate { it.roomId to it.spaceId },
        )
    }

    @Test
    fun start_controlRoom_isNotListed() = runTest {
        commitLinked(RoomId(Uuid.random()), RoomType.TEXT_CHANNEL)

        startService()

        assertFalse(service.rooms.value.any { it.roomId == spaceId.roomId })
    }

    @Test
    fun start_linkedRoomTheLocalAccountIsInvitedTo_isNotListed() = runTest {
        commitLinked(RoomId(Uuid.random()), RoomType.TEXT_CHANNEL, localStatus = RoomMemberStatus.INVITED)

        startService()

        assertTrue(service.rooms.value.isEmpty())
    }

    @Test
    fun start_linkedRoomNamedInTheControlScope_usesThatName() = runTest {
        val linked = RoomId(Uuid.random())
        commitLinked(linked, RoomType.TEXT_CHANNEL)
        metadata.replace(
            MetadataSubject.Room(linked),
            spaceId.roomId,
            listOf(MetadataEntry("name", "lobby")),
            emptyList()
        )
        metadata.replace(
            MetadataSubject.Room(linked),
            RoomId(Uuid.random()),
            listOf(MetadataEntry("name", "other")),
            emptyList()
        )

        startService()

        assertEquals("lobby", service.rooms.value.single { it.roomId == linked }.name)
    }

    @Test
    fun start_linkedRoomWithoutControlName_usesTheGenesisName() = runTest {
        val linked = RoomId(Uuid.random())
        commitLinked(linked, RoomType.TEXT_CHANNEL)

        startService()

        assertEquals("linked", service.rooms.value.single { it.roomId == linked }.name)
    }

    @Test
    fun start_spaceArchived_listsItsRoomsArchivedAndStandaloneRoomsNot() = runTest {
        val standalone = RoomId(Uuid.random())
        val linked = RoomId(Uuid.random())
        commit(standalone, RoomType.TEXT_CHANNEL, null)
        commitLinked(linked, RoomType.TEXT_CHANNEL, spaceSettings = RoomSettings.STANDALONE.copy(archived = true))

        startService()

        assertEquals(
            mapOf(standalone to false, linked to true),
            service.rooms.value.associate { it.roomId to it.archived },
        )
    }

    @Test
    fun start_roomArchivedByItself_isListedArchived() = runTest {
        val own = RoomId(Uuid.random())
        rooms.commitFold(
            roomId = own,
            name = "own",
            type = RoomType.TEXT_CHANNEL,
            spaceId = null,
            settings = RoomSettings.STANDALONE.copy(archived = true),
            members = listOf(RoomMember(localAccount, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)),
            boundaries = emptyMap(),
        )

        startService()

        assertTrue(service.rooms.value.single().archived)
    }

    @Test
    fun start_controlCommit_refreshesTheListedNameAndArchive() = runTest {
        val linked = RoomId(Uuid.random())
        commitLinked(linked, RoomType.TEXT_CHANNEL)
        startService()
        assertEquals("linked", service.rooms.value.single { it.roomId == linked }.name)

        metadata.replace(
            MetadataSubject.Room(linked),
            spaceId.roomId,
            listOf(MetadataEntry("name", "lobby")),
            emptyList()
        )
        commitLinked(linked, RoomType.TEXT_CHANNEL, spaceSettings = RoomSettings.STANDALONE.copy(archived = true))
        changes.emit(RoomStateChange.SpaceChanged(spaceId))
        runCurrent()

        val room = service.rooms.value.single { it.roomId == linked }
        assertEquals("lobby", room.name)
        assertTrue(room.archived)
    }

    @Test
    fun start_severalRoomsOfOneSpace_readTheControlViewOncePerRefresh() = runTest {
        commitLinked(RoomId(Uuid.random()), RoomType.TEXT_CHANNEL)
        commitLinked(RoomId(Uuid.random()), RoomType.TEXT_CHANNEL)
        commitLinked(RoomId(Uuid.random()), RoomType.VOICE_CHANNEL)
        startService()
        countingSpaces.catalogReads = 0

        changes.emit(RoomStateChange.SpaceChanged(spaceId))
        runCurrent()

        assertEquals(1, countingSpaces.catalogReads)
    }

    @Test
    fun start_severalRoomsOfOneSpace_readTheRoomMetadataOncePerSpace() = runTest {
        commitLinked(RoomId(Uuid.random()), RoomType.TEXT_CHANNEL)
        commitLinked(RoomId(Uuid.random()), RoomType.TEXT_CHANNEL)
        commitLinked(RoomId(Uuid.random()), RoomType.VOICE_CHANNEL)
        startService()
        countingMetadata.reads = 0

        changes.emit(RoomStateChange.SpaceChanged(spaceId))
        runCurrent()

        assertEquals(1, countingMetadata.reads)
        assertEquals(3, service.rooms.value.size)
    }

    @Test
    fun start_severalRoomsOfOneSpace_readTheMemberRowsInOneRead() = runTest {
        commitLinked(RoomId(Uuid.random()), RoomType.TEXT_CHANNEL)
        commitLinked(RoomId(Uuid.random()), RoomType.TEXT_CHANNEL)
        commitLinked(RoomId(Uuid.random()), RoomType.VOICE_CHANNEL)
        startService()
        countingRooms.reset()

        changes.emit(RoomStateChange.SpaceChanged(spaceId))
        runCurrent()

        assertEquals(1, countingRooms.batchedReads)
        // The one per-room read left is the control room's own member list, loaded once per space.
        assertEquals(1, countingRooms.singleRoomReads)
        assertEquals(3, service.rooms.value.size)
    }

    @Test
    fun start_roomClaimingAKnownSpaceWithoutTheLink_isListedAsStandalone() = runTest {
        val linked = RoomId(Uuid.random())
        val claiming = RoomId(Uuid.random())
        commitLinked(linked, RoomType.TEXT_CHANNEL)
        commit(claiming, RoomType.TEXT_CHANNEL, spaceId)

        startService()

        assertNull(service.rooms.value.single { it.roomId == claiming }.spaceId)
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

        assertEquals(Outcome.Refused(RoomEventRefusal.SpaceRoom), outcome)
    }

    @Test
    fun membershipMutators_linkedSpaceRoom_areRefusedSpaceRoom() = runTest {
        val spaceRoom = RoomId(Uuid.random())
        commitLinked(spaceRoom, RoomType.TEXT_CHANNEL)
        val refused = Outcome.Refused(RoomEventRefusal.SpaceRoom)

        assertEquals(refused, service.addMember(spaceRoom, spaceOwner))
        assertEquals(refused, service.removeMember(spaceRoom, spaceOwner))
        assertEquals(refused, service.grantAdmin(spaceRoom, spaceOwner))
        assertEquals(refused, service.revokeAdmin(spaceRoom, spaceOwner))
    }

    @Test
    fun membershipMutators_controlRoom_areRefusedSpaceRoom() = runTest {
        commitLinked(RoomId(Uuid.random()), RoomType.TEXT_CHANNEL)
        val refused = Outcome.Refused(RoomEventRefusal.SpaceRoom)

        assertEquals(refused, service.addMember(spaceId.roomId, spaceOwner))
        assertEquals(refused, service.removeMember(spaceId.roomId, spaceOwner))
        assertEquals(refused, service.grantAdmin(spaceId.roomId, spaceOwner))
        assertEquals(refused, service.revokeAdmin(spaceId.roomId, spaceOwner))
    }

    @Test
    fun leaveRoom_roomClaimingASpaceWithoutTheLink_reachesThePublish() = runTest {
        val claiming = RoomId(Uuid.random())
        commit(claiming, RoomType.TEXT_CHANNEL, spaceId, setOf(AccessBit.READ))

        // The projector double refuses every publish: reaching it means the link rule let the leave through.
        assertFailsWith<IllegalStateException> { service.leaveRoom(claiming) }
    }

    private val friend = AccountId("friend")

    /** The pair's DM id; both accounts are known to the identity store, so the directory knows the room. */
    private suspend fun directRoomWithFriend(): RoomId {
        identities.accounts[localAccount.id] = AccountIdentity(localAccount, "local")
        identities.accounts[friend.id] = AccountIdentity(friend, "friend")
        return checkNotNull(directRooms.roomWith(friend))
    }

    private suspend fun commitDirect(room: RoomId) = rooms.commitFold(
        roomId = room,
        name = "",
        type = RoomType.DIRECT,
        spaceId = null,
        settings = RoomSettings.STANDALONE,
        members = listOf(localAccount, friend).map {
            RoomMember(it, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, accessBits = AccessBit.GRANTABLE)
        },
        boundaries = emptyMap(),
    )

    private suspend fun textIn(
        room: RoomId,
        sender: AccountId,
        state: VerificationState = VerificationState.VERIFIED,
    ): DagPayload {
        val node = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = room,
            senderAccountId = sender,
            authorDeviceId = PeerId("device"),
            prevIds = emptyList(),
            createdAt = epochSeconds(2L),
            text = "hi",
        )
        messages.insert(node, false, true, state)
        return node
    }

    @Test
    fun room_directRoomWithNoStoredRow_returnsDetailsOfThePair() = runTest {
        val dm = directRoomWithFriend()

        val details = assertNotNull(service.room(dm))

        assertEquals(RoomType.DIRECT, details.type)
        assertEquals(friend, details.directAccount)
        assertEquals(AccessBit.GRANTABLE, details.accessBits)
        assertEquals(
            setOf(localAccount, friend),
            details.members.filter { it.status == RoomMemberStatus.ACTIVE && it.role == RoomMemberRole.MEMBER }
                .map { it.accountId }.toSet(),
        )
        assertEquals(2, details.members.size)
    }

    @Test
    fun room_directRoomWithNoStoredRow_hasNoContentFlags() = runTest {
        val details = assertNotNull(service.room(directRoomWithFriend()))

        assertFalse(details.ownContent)
        assertFalse(details.othersContent)
        assertFalse(details.ownStart)
        assertFalse(details.hasNewerContent)
    }

    @Test
    fun room_unknownRoomThatIsNoDm_isNull() = runTest {
        directRoomWithFriend()

        assertNull(service.room(RoomId(Uuid.random())))
    }

    @Test
    fun room_directRoomOfTwoOtherAccounts_isNull() = runTest {
        val carol = AccountId("carol")
        directRoomWithFriend()
        identities.accounts[carol.id] = AccountIdentity(carol, "carol")
        val others = RoomIds.directRoomId(DefaultCryptoProvider(), friend, carol)

        assertNull(service.room(others))
    }

    @Test
    fun room_storedDirectRoom_namesTheOtherAccount() = runTest {
        val dm = directRoomWithFriend()
        commitDirect(dm)

        val details = assertNotNull(service.room(dm))

        assertEquals(friend, details.directAccount)
        assertEquals(RoomType.DIRECT, details.type)
    }

    @Test
    fun room_ordinaryRoom_hasNoDirectAccount() = runTest {
        seed(VerificationState.VERIFIED)

        assertNull(assertNotNull(service.room(roomId)).directAccount)
    }

    @Test
    fun room_textFromLocalOnly_setsOwnContentOnly() = runTest {
        val dm = directRoomWithFriend()
        commitDirect(dm)
        textIn(dm, localAccount)

        val details = assertNotNull(service.room(dm))

        assertTrue(details.ownContent)
        assertFalse(details.othersContent)
    }

    @Test
    fun room_textFromTheOtherOnly_setsOthersContentOnly() = runTest {
        val dm = directRoomWithFriend()
        commitDirect(dm)
        textIn(dm, friend)

        val details = assertNotNull(service.room(dm))

        assertFalse(details.ownContent)
        assertTrue(details.othersContent)
    }

    @Test
    fun room_directRoomWhoseGenesisTheLocalAccountAuthored_hasNoOwnStart() = runTest {
        val dm = directRoomWithFriend()
        commitDirect(dm)
        genesisIn(dm, localAccount)

        assertFalse(assertNotNull(service.room(dm)).ownStart)
    }

    @Test
    fun room_groupRoomWhoseGenesisTheLocalAccountAuthored_hasOwnStart() = runTest {
        rooms.ensureRoomExists(roomId, RoomType.TEXT_CHANNEL, "general")
        genesisIn(roomId, localAccount)

        assertTrue(assertNotNull(service.room(roomId)).ownStart)
    }

    private suspend fun genesisIn(room: RoomId, sender: AccountId) {
        val node = DagPayload.RoomEvent(
            messageId = MessageId(Uuid.random()),
            roomId = room,
            senderAccountId = sender,
            authorDeviceId = PeerId("device"),
            prevIds = emptyList(),
            createdAt = epochSeconds(1L),
            eventBytes = ByteArray(1),
        )
        messages.insert(node, false, true, VerificationState.VERIFIED)
    }

    @Test
    fun start_directRoomWithContent_listsTheFlags() = runTest {
        val dm = directRoomWithFriend()
        commitDirect(dm)
        textIn(dm, localAccount)
        textIn(dm, friend)
        genesisIn(dm, localAccount)

        startService()

        val details = service.rooms.value.single { it.roomId == dm }
        assertTrue(details.ownContent)
        assertTrue(details.othersContent)
        assertFalse(details.ownStart)
        assertEquals(friend, details.directAccount)
    }

    @Test
    fun start_textFromTheOtherIngestedAfterTheFoldCommitted_setsOthersContent() = runTest {
        val dm = directRoomWithFriend()
        commitDirect(dm)
        startService()
        assertFalse(service.rooms.value.single { it.roomId == dm }.othersContent)

        val node = textIn(dm, friend)
        pipeline.emit(IngestResult.Inserted(node))
        runCurrent()

        assertTrue(service.rooms.value.single { it.roomId == dm }.othersContent)
    }

    @Test
    fun start_textSentByLocalAfterTheFoldCommitted_setsOwnContent() = runTest {
        val dm = directRoomWithFriend()
        commitDirect(dm)
        startService()
        assertFalse(service.rooms.value.single { it.roomId == dm }.ownContent)

        dagEngine.emitAppended(textIn(dm, localAccount))
        runCurrent()

        assertTrue(service.rooms.value.single { it.roomId == dm }.ownContent)
    }

    @Test
    fun start_textVerifiedAfterBeingPending_setsOthersContent() = runTest {
        val dm = directRoomWithFriend()
        commitDirect(dm)
        startService()
        val node = textIn(dm, friend, VerificationState.VERIFIED)

        dagEngine.emit(VerificationStateChange(node.messageId, dm, VerificationState.PENDING, VerificationState.VERIFIED))
        runCurrent()

        assertTrue(service.rooms.value.single { it.roomId == dm }.othersContent)
    }

    @Test
    fun start_textInARoomWhoseFlagIsAlreadySet_doesNotRefreshTheList() = runTest {
        val dm = directRoomWithFriend()
        commitDirect(dm)
        textIn(dm, friend)
        startService()
        val reads = countingRooms.batchedReads

        pipeline.emit(IngestResult.Inserted(textIn(dm, friend)))
        runCurrent()

        assertEquals(reads, countingRooms.batchedReads)
    }

    @Test
    fun membershipMutators_storedDirectRoom_areRefusedDirectRoom() = runTest {
        val dm = directRoomWithFriend()
        commitDirect(dm)

        assertDirectRefusals(dm)
    }

    @Test
    fun membershipMutators_directRoomNotYetStored_areRefusedDirectRoom() = runTest {
        assertDirectRefusals(directRoomWithFriend())
    }

    private suspend fun assertDirectRefusals(dm: RoomId) {
        val refused = Outcome.Refused(RoomEventRefusal.DirectRoom)

        assertEquals(refused, service.addMember(dm, friend))
        assertEquals(refused, service.removeMember(dm, friend))
        assertEquals(refused, service.grantAdmin(dm, friend))
        assertEquals(refused, service.revokeAdmin(dm, friend))
        assertEquals(refused, service.leaveRoom(dm))
    }
}

/** A [SpaceRepository] that counts catalog reads, one per control view loaded. */
private class CatalogReadCounter(private val delegate: FakeSpaceRepository) : SpaceRepository by delegate {
    var catalogReads = 0

    override suspend fun catalogOf(spaceId: SpaceId): SpaceCatalog {
        catalogReads++
        return delegate.catalogOf(spaceId)
    }
}

/** Counts the metadata reads a refresh makes, whether per space or per room. */
private class MetadataReadCounter(private val delegate: FakeMetadataRepository) : MetadataRepository by delegate {
    var reads = 0

    override suspend fun entriesOf(subject: MetadataSubject, scopeRoom: RoomId): List<MetadataEntry> {
        reads++
        return delegate.entriesOf(subject, scopeRoom)
    }

    override suspend fun entriesOfKind(
        kind: MetadataSubjectKind,
        scopeRoom: RoomId,
    ): Map<MetadataSubject, List<MetadataEntry>> {
        reads++
        return delegate.entriesOfKind(kind, scopeRoom)
    }
}

/** Counts the member reads a refresh makes: one batched read versus a read per room. */
private class MemberReadCounter(private val delegate: FakeRoomRepository) : RoomRepository by delegate {
    var batchedReads = 0
    var singleRoomReads = 0

    fun reset() {
        batchedReads = 0
        singleRoomReads = 0
    }

    override suspend fun memberStatusesOfRooms(roomIds: Collection<RoomId>): Map<RoomId, List<RoomMember>> {
        batchedReads++
        return delegate.memberStatusesOfRooms(roomIds)
    }

    override suspend fun memberStatusesOfRoom(roomId: RoomId): List<RoomMember> {
        singleRoomReads++
        return delegate.memberStatusesOfRoom(roomId)
    }

    override suspend fun memberRowOf(roomId: RoomId, accountId: AccountId): RoomMember? {
        singleRoomReads++
        return delegate.memberRowOf(roomId, accountId)
    }
}
