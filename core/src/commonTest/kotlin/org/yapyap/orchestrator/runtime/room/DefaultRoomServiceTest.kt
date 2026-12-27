package org.yapyap.orchestrator.runtime.room

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.ServiceWorld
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
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.testfixtures.RoomWrite
import org.yapyap.testfixtures.RoomWriteKind
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultRoomServiceTest {

    private val world = ServiceWorld()
    private val localAccount = world.localAccount
    private val roomId = RoomId(Uuid.random())
    private val rooms = world.stores.rooms
    private val countingRooms = MemberReadCounter(rooms)
    private val messages = world.stores.messages
    private val countingSpaces = CatalogReadCounter(world.stores.spaces)
    private val countingMetadata = MetadataReadCounter(world.stores.metadata)
    private val directRooms = DefaultDirectRooms(world.stores.identity, world.identities, world.crypto)
    private val service = DefaultRoomService(
        world.roomEvents, countingRooms, messages, world.pipeline, world.dagEngine, world.stores.identity,
        world.identities, SpaceViewReader(countingRooms, countingSpaces, world.crypto), countingMetadata, directRooms,
    )

    @AfterTest
    fun closeWorld() = world.close()

    private suspend fun seed(state: VerificationState): DagPayload {
        rooms.ensureRoomExists(roomId, RoomType.TEXT_CHANNEL, "general")
        return insertNode(state)
    }

    private suspend fun insertNode(state: VerificationState): DagPayload = world.text(roomId, localAccount, state)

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
        world.text(other, localAccount, VerificationState.UNSUPPORTED)

        assertFalse(assertNotNull(service.room(roomId)).hasNewerContent)
    }

    @Test
    fun start_unsupportedNodeIngestedInRoom_setsHasNewerContent() = runTest {
        seed(VerificationState.VERIFIED)
        startService()
        assertFalse(newerContent())

        val node = insertNode(VerificationState.UNSUPPORTED)
        world.pipeline.emit(IngestResult.Inserted(node, verificationState = VerificationState.UNSUPPORTED))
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
        world.pipeline.emit(IngestResult.Inserted(node, verificationState = VerificationState.VERIFIED))
        runCurrent()

        assertFalse(newerContent())
    }

    @Test
    fun start_unsupportedNodeBecomesVerified_clearsHasNewerContent() = runTest {
        val node = seed(VerificationState.UNSUPPORTED)
        startService()
        assertTrue(newerContent())

        messages.updateVerificationState(node.messageId, VerificationState.VERIFIED)
        world.dagEngine.emit(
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
        world.dagEngine.emit(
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
        world.dagEngine.emit(
            VerificationStateChange(node.messageId, roomId, VerificationState.PENDING, VerificationState.REJECTED),
        )
        runCurrent()

        assertFalse(newerContent())
    }

    private val spaceId = SpaceId(RoomId(Uuid.random()))

    private suspend fun seedAccounts(vararg accounts: AccountId) {
        for (account in accounts) world.account(account)
    }

    private suspend fun commit(room: RoomId, type: RoomType, space: SpaceId?, memberBits: Set<AccessBit> = emptySet()) {
        seedAccounts(localAccount)
        world.commitRoom(
            room,
            type,
            listOf(
                RoomMember(localAccount, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, accessBits = memberBits),
            ),
            name = "committed",
            space = space,
        )
    }

    private val spaceOwner = AccountId("space-owner")
    private val spaceLinks = mutableMapOf<RoomId, RoomType>()

    /** A room that belongs to [spaceId] by the link rule: committed control room, catalog entry, owner of the space. */
    private suspend fun commitLinked(
        room: RoomId,
        type: RoomType,
        spaceSettings: RoomSettings = RoomSettings.STANDALONE,
        localStatus: RoomMemberStatus = RoomMemberStatus.ACTIVE,
    ) {
        seedAccounts(localAccount, spaceOwner)
        spaceLinks[room] = type
        world.commitRoom(
            spaceId.roomId,
            RoomType.SPACE_CONTROL,
            listOf(RoomMember(spaceOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE)),
            name = "space",
            settings = spaceSettings,
            catalog = SpaceCatalog(
                links = spaceLinks.toMap(),
                access = emptyMap(),
                archivedRooms = emptySet(),
                formerOwners = emptySet(),
                roles = emptyList(),
                assignments = emptyMap(),
            ),
        )
        world.commitRoom(
            room,
            type,
            listOf(
                RoomMember(spaceOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
                RoomMember(localAccount, RoomMemberRole.MEMBER, localStatus, accessBits = setOf(AccessBit.READ)),
            ),
            name = "linked",
            space = spaceId,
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
        world.metadata(MetadataSubject.Room(linked), spaceId.roomId, mapOf("name" to "lobby"))
        world.metadata(MetadataSubject.Room(linked), RoomId(Uuid.random()), mapOf("name" to "other"))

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
        seedAccounts(localAccount)
        world.commitRoom(
            own,
            RoomType.TEXT_CHANNEL,
            listOf(RoomMember(localAccount, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)),
            name = "own",
            settings = RoomSettings.STANDALONE.copy(archived = true),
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

        world.metadata(MetadataSubject.Room(linked), spaceId.roomId, mapOf("name" to "lobby"))
        commitLinked(linked, RoomType.TEXT_CHANNEL, spaceSettings = RoomSettings.STANDALONE.copy(archived = true))
        world.roomEvents.changes.emit(RoomStateChange.SpaceChanged(spaceId))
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

        world.roomEvents.changes.emit(RoomStateChange.SpaceChanged(spaceId))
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

        world.roomEvents.changes.emit(RoomStateChange.SpaceChanged(spaceId))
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

        world.roomEvents.changes.emit(RoomStateChange.SpaceChanged(spaceId))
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
        assertEquals(emptyList(), world.roomEvents.writes)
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
        assertEquals(emptyList(), world.roomEvents.writes)
    }

    @Test
    fun membershipMutators_controlRoom_areRefusedSpaceRoom() = runTest {
        commitLinked(RoomId(Uuid.random()), RoomType.TEXT_CHANNEL)
        val refused = Outcome.Refused(RoomEventRefusal.SpaceRoom)

        assertEquals(refused, service.addMember(spaceId.roomId, spaceOwner))
        assertEquals(refused, service.removeMember(spaceId.roomId, spaceOwner))
        assertEquals(refused, service.grantAdmin(spaceId.roomId, spaceOwner))
        assertEquals(refused, service.revokeAdmin(spaceId.roomId, spaceOwner))
        assertEquals(emptyList(), world.roomEvents.writes)
    }

    @Test
    fun leaveRoom_roomClaimingASpaceWithoutTheLink_reachesThePublish() = runTest {
        val claiming = RoomId(Uuid.random())
        commit(claiming, RoomType.TEXT_CHANNEL, spaceId, setOf(AccessBit.READ))

        assertEquals(Outcome.Published, service.leaveRoom(claiming))

        assertEquals(
            listOf(RoomWrite(RoomWriteKind.MEMBER_REMOVE, claiming, localAccount)),
            world.roomEvents.writes,
        )
    }

    private val friend = AccountId("friend")

    /** The pair's DM id; both accounts are known to the identity store, so the directory knows the room. */
    private suspend fun directRoomWithFriend(): RoomId {
        seedAccounts(localAccount, friend)
        return checkNotNull(directRooms.roomWith(friend))
    }

    private suspend fun commitDirect(room: RoomId) = world.commitRoom(
        room,
        RoomType.DIRECT,
        listOf(localAccount, friend).map {
            RoomMember(it, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, accessBits = AccessBit.GRANTABLE)
        },
        name = "",
    )

    private suspend fun textIn(
        room: RoomId,
        sender: AccountId,
        state: VerificationState = VerificationState.VERIFIED,
    ): DagPayload = world.text(room, sender, state)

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
        seedAccounts(carol)
        val others = RoomIds.directRoomId(world.crypto, friend, carol)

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

    private suspend fun genesisIn(room: RoomId, sender: AccountId) = world.event(room, sender)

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
        world.pipeline.emit(IngestResult.Inserted(node))
        runCurrent()

        assertTrue(service.rooms.value.single { it.roomId == dm }.othersContent)
    }

    @Test
    fun start_textSentByLocalAfterTheFoldCommitted_setsOwnContent() = runTest {
        val dm = directRoomWithFriend()
        commitDirect(dm)
        startService()
        assertFalse(service.rooms.value.single { it.roomId == dm }.ownContent)

        world.dagEngine.emitAppended(textIn(dm, localAccount))
        runCurrent()

        assertTrue(service.rooms.value.single { it.roomId == dm }.ownContent)
    }

    @Test
    fun start_textVerifiedAfterBeingPending_setsOthersContent() = runTest {
        val dm = directRoomWithFriend()
        commitDirect(dm)
        val node = textIn(dm, friend, VerificationState.PENDING)
        startService()
        assertFalse(service.rooms.value.single { it.roomId == dm }.othersContent)

        messages.updateVerificationState(node.messageId, VerificationState.VERIFIED)
        world.dagEngine.emit(
            VerificationStateChange(node.messageId, dm, VerificationState.PENDING, VerificationState.VERIFIED),
        )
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

        world.pipeline.emit(IngestResult.Inserted(textIn(dm, friend)))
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
private class CatalogReadCounter(private val delegate: SpaceRepository) : SpaceRepository by delegate {
    var catalogReads = 0

    override suspend fun catalogOf(spaceId: SpaceId): SpaceCatalog {
        catalogReads++
        return delegate.catalogOf(spaceId)
    }
}

/** Counts the metadata reads a refresh makes, whether per space or per room. */
private class MetadataReadCounter(private val delegate: MetadataRepository) : MetadataRepository by delegate {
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
private class MemberReadCounter(private val delegate: RoomRepository) : RoomRepository by delegate {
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
