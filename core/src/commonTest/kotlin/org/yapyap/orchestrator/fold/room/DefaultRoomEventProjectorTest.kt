package org.yapyap.orchestrator.fold.room

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagEngine
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.dag.MessageAuthorization
import org.yapyap.orchestrator.dag.MessageDraft
import org.yapyap.orchestrator.dag.RoomCreatedDraft
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.dag.VerificationStateChange
import org.yapyap.orchestrator.file.MediaPush
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.fold.global.NetworkPolicySource
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.store.DirectStanding
import org.yapyap.orchestrator.store.PairRelation
import org.yapyap.orchestrator.store.RelationState
import org.yapyap.orchestrator.store.Room
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccessBits
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.Invite
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MetadataBounds
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.RecoveryRequest
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingEntry
import org.yapyap.protocol.envelopes.SettingKeys
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.routing.message.FakeInboundMessagePipeline
import org.yapyap.routing.router.AccountPushReport
import org.yapyap.routing.router.Audience
import org.yapyap.testfixtures.FakeIdentityResolver
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeMetadataRepository
import org.yapyap.testfixtures.FakeSpaceRepository
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.NoDirectRooms
import org.yapyap.testfixtures.NoopMessageCarrier
import org.yapyap.testfixtures.RecordingOutgoingAttachments
import org.yapyap.testfixtures.RecordingRoomFoldStore
import org.yapyap.testfixtures.RoomFoldRowsSink
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.fileIdOfName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Projector tests (§9, projector level): the adapter + commit around the fuzz-pinned
 * core — genesis merge, member recompute (REMOVED retained, re-add reactivates),
 * deferral for unknown accounts, re-fold triggers, the no-genesis skip, and the
 * zero verdict/flag-write regression. Authorship is precomputed: rows are seeded
 * directly with the engine's verdicts/flags, no crypto involved.
 */
private val ROwner = AccountId("rp-owner")
private val RAdmin = AccountId("rp-admin")
private val RMember = AccountId("rp-member")
private val ROutsider = AccountId("rp-outsider")
private val RDevice = PeerId("rp-device")

private fun roomCreated(name: String = "room", members: List<AccountId> = emptyList()) =
    RoomEventPayload.RoomCreated(members, name, RoomType.TEXT_CHANNEL, null)

private data class MemberCell(
    var role: RoomMemberRole,
    var status: RoomMemberStatus,
    var removalNodeId: MessageId? = null,
)

/** Precise in-memory [RoomRepository]: rooms + full member rows for assertions. */
private class RecordingRoomRepository : RoomRepository, RoomFoldRowsSink {
    data class RoomCell(var name: String, var type: RoomType, var spaceId: SpaceId?)

    val rooms = mutableMapOf<RoomId, RoomCell>()
    val members = mutableMapOf<Pair<RoomId, AccountId>, MemberCell>()

    override suspend fun membersOfRoom(roomId: RoomId): List<AccountId> =
        // Mirror the ACTIVE-only access read.
        members.filter { (key, cell) -> key.first == roomId && cell.status == RoomMemberStatus.ACTIVE }
            .map { it.key.second }

    override suspend fun memberStatusesOfRoom(roomId: RoomId): List<RoomMember> =
        members.filter { (key, _) -> key.first == roomId }
            .map { (key, cell) -> RoomMember(key.second, cell.role, cell.status, cell.removalNodeId) }

    override suspend fun memberStatusesOfRooms(roomIds: Collection<RoomId>): Map<RoomId, List<RoomMember>> =
        roomIds.associateWith { memberStatusesOfRoom(it) }.filterValues { it.isNotEmpty() }

    override suspend fun memberRowOf(roomId: RoomId, accountId: AccountId): RoomMember? =
        members[roomId to accountId]
            ?.let { RoomMember(accountId, it.role, it.status, it.removalNodeId) }

    override suspend fun roomsOfPeer(peerId: PeerId): List<RoomId> = error("not used")

    override suspend fun roomsOfAccount(accountId: AccountId): List<RoomId> = error("not used")

    override suspend fun ensureRoomExists(roomId: RoomId, type: RoomType, name: String) {
        rooms.getOrPut(roomId) { RoomCell(name, type, null) }
    }

    override suspend fun upsertMember(
        roomId: RoomId,
        accountId: AccountId,
        role: RoomMemberRole,
        status: RoomMemberStatus,
        removalNodeId: MessageId?,
    ) {
        members[roomId to accountId] = MemberCell(role, status, removalNodeId)
    }

    override suspend fun removeMember(roomId: RoomId, accountId: AccountId) {
        members[roomId to accountId]?.status = RoomMemberStatus.REMOVED
    }

    override suspend fun allChatRoomIds(): List<RoomId> =
        rooms.keys.filter { it != RoomId.GLOBAL }

    override suspend fun allChatRooms(): List<Room> = allChatRoomIds().mapNotNull { roomOf(it) }

    override suspend fun directStandings(local: AccountId): List<DirectStanding> = emptyList()

    override suspend fun roomOf(roomId: RoomId): Room? =
        rooms[roomId]?.let { Room(roomId, it.spaceId, it.type, it.name, RoomSettings.STANDALONE) }

    var settings: RoomSettings = RoomSettings.STANDALONE
    val rows = mutableMapOf<Pair<RoomId, AccountId>, RoomMember>()

    override suspend fun commitFold(
        roomId: RoomId,
        name: String,
        type: RoomType,
        spaceId: SpaceId?,
        settings: RoomSettings,
        members: Collection<RoomMember>,
        boundaries: Map<Pair<AccountId, AccessBit>, MessageId>,
    ) {
        val cell = rooms.getOrPut(roomId) { RoomCell(name, type, null) }
        cell.name = name
        cell.type = type
        cell.spaceId = spaceId
        this.settings = settings
        this.members.keys.removeAll { it.first == roomId }
        rows.keys.removeAll { it.first == roomId }
        for (member in members) {
            this.members[roomId to member.accountId] = MemberCell(member.role, member.status, member.removalNodeId)
            rows[roomId to member.accountId] = member
        }
    }

    override suspend fun roomsOfSpace(spaceId: SpaceId): List<Room> = error("not used")

    override suspend fun controlRoomIds(): List<RoomId> =
        rooms.filterValues { it.type == RoomType.SPACE_CONTROL }.keys.toList()
}

private class FakeGlobalEventProjector : GlobalEventProjector {
    override suspend fun deviceAddedAt(deviceId: PeerId): Instant? = null
    private val _changes = MutableSharedFlow<IdentityStateChange>(extraBufferCapacity = 64)
    override val stateChanges: Flow<IdentityStateChange> = _changes.asSharedFlow()

    fun emit(change: IdentityStateChange) {
        _changes.tryEmit(change)
    }

    override fun start(scope: CoroutineScope) = Unit
    override suspend fun stop() = Unit
    override suspend fun publishGenesisAccount(
        account: AccountIdentity,
        device: DeviceIdentity,
        deviceType: DeviceType,
        torEndpoint: TorEndpoint,
        accountKeySignature: ByteArray,
    ) = error("not used")

    override suspend fun publishSponsoredNewAccount(invite: Invite, grantAdmin: Boolean) = error("not used")
    override suspend fun publishOwnAccountDevice(invite: Invite) = error("not used")
    override suspend fun publishRelayedDevice(request: RecoveryRequest) = error("not used")
    override suspend fun publishGrantAdmin(targetAccountId: AccountId) = error("not used")
    override suspend fun publishRemoveAdmin(targetAccountId: AccountId) = error("not used")
    override suspend fun publishRemoveAccount(targetAccountId: AccountId, successorAccountId: AccountId?) =
        error("not used")

    override suspend fun publishUpdateAccountMetadata(entries: List<MetadataEntry>, media: List<MediaEntry>) =
        error("not used")
    override suspend fun publishSetSignedPreKey(spk: SignedPreKey) = error("not used")
    override val networkPolicySource: StateFlow<NetworkPolicySource> =
        MutableStateFlow(NetworkPolicySource.Default)
    override suspend fun publishSetNetworkPolicySource(url: String) = error("not used")
    override suspend fun publishSetDeviceServices(services: List<DeviceService>) = error("not used")
    override suspend fun publishSetPushTarget(target: PushTarget?) = error("not used")
    override suspend fun publishRemoveDevice(targetDeviceId: PeerId) = error("not used")
    override suspend fun activeDevicesAddedBy(authorDeviceId: PeerId): List<PeerId> = error("not used")
    override suspend fun seedProvisionalMember(accountId: AccountId) = Unit
}

private class FakeRouter : NoopMessageCarrier() {
    val sent = mutableListOf<Pair<AccountId, DagPayload>>()

    override suspend fun sendMessage(
        target: AccountId,
        payload: DagPayload,
        audience: Audience,
        wakeOnOffline: Boolean,
    ): AccountPushReport {
        sent.add(target to payload)
        return super.sendMessage(target, payload, audience, wakeOnOffline)
    }
}

/**
 * Engine double that stores what the projector appends into [messages], authored by [ROwner]: chained nodes
 * hang off the room frontier, a join keeps the parents it is given and is stored as an orphan.
 */
private class StoringDagEngine(private val messages: FakeMessageRepository) : DagEngine {
    private val changes = MutableSharedFlow<VerificationStateChange>(extraBufferCapacity = 64)
    override val verificationStateChanges: Flow<VerificationStateChange> = changes.asSharedFlow()
    override val appended: Flow<DagPayload> = emptyFlow()
    var tick = 5_000L

    private fun payloadOf(roomId: RoomId, prevIds: List<MessageId>, event: RoomEventPayload) = DagPayload.RoomEvent(
        messageId = MessageId(Uuid.random()),
        roomId = roomId,
        senderAccountId = ROwner,
        authorDeviceId = RDevice,
        prevIds = prevIds,
        createdAt = epochSeconds(tick++),
        eventBytes = event.encode(),
        authorSignature = byteArrayOf(0x01),
    )

    fun emitChange(change: VerificationStateChange) {
        changes.tryEmit(change)
    }

    override suspend fun append(roomId: RoomId, draft: MessageDraft): DagPayload {
        val prev = messages.findRoomFrontier(roomId).map { it.payload.messageId }
        val payload = when (draft) {
            is MessageDraft.RoomEvent -> payloadOf(roomId, prev, draft.event)
            is MessageDraft.Pin -> DagPayload.Pin(
                MessageId(Uuid.random()), roomId, ROwner, RDevice, prev, epochSeconds(tick++), draft.target, draft.op,
                authorSignature = byteArrayOf(0x01),
            )

            else -> error("not used")
        }
        messages.insert(payload, false, true, VerificationState.VERIFIED)
        return payload
    }

    override suspend fun ensureDirectGenesis(other: AccountId): DagPayload.RoomEvent? = error("not used")

    override suspend fun createRoom(draft: RoomCreatedDraft): DagPayload.RoomEvent {
        val event = RoomEventPayload.RoomCreated(
            draft.memberAccountIds.toList(), draft.roomName, draft.roomType, draft.spaceId,
            draft.owner, draft.settings, draft.bans,
        )
        val payload = payloadOf(RoomId(Uuid.random()), emptyList(), event)
        messages.insert(payload, false, true, VerificationState.VERIFIED)
        return payload
    }

    override suspend fun appendJoin(roomId: RoomId, parents: List<MessageId>): DagPayload.RoomEvent {
        val payload = payloadOf(roomId, parents, RoomEventPayload.MemberJoin())
        val held = parents.all { messages.findById(it) != null }
        messages.insert(payload, !held, held, VerificationState.VERIFIED)
        return payload
    }

    override suspend fun ingest(payload: DagPayload): IngestResult? = error("not used")
    override suspend fun reverifyPendingFor(deviceId: PeerId): List<VerificationStateChange> = error("not used")
    override suspend fun reverifyAllPending(): List<VerificationStateChange> = error("not used")
    override suspend fun reverifyAllUnsupported(): List<VerificationStateChange> = emptyList()
}

private class Harness {
    val messageRepo = FakeMessageRepository()
    val roomRepo = RecordingRoomRepository()
    val identityRepo = InMemoryIdentityStore()
    val pipeline = FakeInboundMessagePipeline()
    val dagEngine = StoringDagEngine(messageRepo)
    val spaceRepo = FakeSpaceRepository()
    val metadataRepo = FakeMetadataRepository()
    val attachments = RecordingOutgoingAttachments()
    val localIdentity = FakeIdentityResolver(ROwner, RDevice)
    val globalProjector = FakeGlobalEventProjector()
    val router = FakeRouter()
    val seen = mutableListOf<RoomStateChange>()
    val foldStore = RecordingRoomFoldStore(roomRepo, spaceRepo, metadataRepo, messageRepo)
    val projector = DefaultRoomEventProjector(
        pipeline = pipeline,
        dagEngine = dagEngine,
        globalEventProjector = globalProjector,
        messageRepository = messageRepo,
        roomRepository = roomRepo,
        foldStore = foldStore,
        identityReader = identityRepo,
        localIdentity = localIdentity,
        cryptoProvider = DefaultCryptoProvider(),
        messageCarrier = router,
        mediaPush = MediaPush(attachments, roomRepo, localIdentity),
        config = MutableStateFlow(OrchestratorConfig()),
        directRooms = NoDirectRooms,
    )
    private var tick = 1000L

    fun startIn(scope: CoroutineScope) {
        // Subscribe first: a replay=0 flow drops emissions with zero collectors,
        // and the boot sweep commits (unlike the global tier's silent baseline).
        scope.launch { projector.stateChanges.collect { seen.add(it) } }
        projector.start(scope)
    }

    /** A booted room owned by [ROwner] with [members], returning its id. */
    suspend fun bootedRoom(
        members: List<AccountId>,
        scope: CoroutineScope,
        event: RoomEventPayload.RoomCreated = roomCreated(members = members),
    ): RoomId {
        val room = RoomId(Uuid.random())
        roomRepo.ensureRoomExists(room, RoomType.UNKNOWN, "")
        known(ROwner, RAdmin, RMember, ROutsider)
        store(roomEvent(room, ROwner, emptyList(), event))
        startIn(scope)
        return room
    }

    fun roomEvent(
        roomId: RoomId,
        author: AccountId,
        prevIds: List<MessageId>,
        event: RoomEventPayload,
    ): DagPayload.RoomEvent = DagPayload.RoomEvent(
        messageId = MessageId(Uuid.random()),
        roomId = roomId,
        senderAccountId = author,
        authorDeviceId = RDevice,
        prevIds = prevIds,
        createdAt = epochSeconds(tick++),
        eventBytes = event.encode(),
        authorSignature = byteArrayOf(0x01),
    )

    fun pin(roomId: RoomId, author: AccountId, prevIds: List<MessageId>, target: MessageId): DagPayload.Pin =
        DagPayload.Pin(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = author,
            authorDeviceId = RDevice,
            prevIds = prevIds,
            createdAt = epochSeconds(tick++),
            target = target,
            op = MarkOp.ADD,
            authorSignature = byteArrayOf(0x01),
        )

    fun text(roomId: RoomId, author: AccountId, prevIds: List<MessageId>): DagPayload.Text =
        DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = author,
            authorDeviceId = RDevice,
            prevIds = prevIds,
            createdAt = epochSeconds(tick++),
            text = "hello",
            authorSignature = byteArrayOf(0x01),
        )

    suspend fun store(
        payload: DagPayload,
        complete: Boolean = true,
        state: VerificationState = VerificationState.VERIFIED,
        orphaned: Boolean = false,
    ) {
        messageRepo.insert(payload, orphaned, complete, state)
    }

    /** Simulates a GLOBAL commit landing identity (the deferral counterpart). */
    suspend fun known(vararg accounts: AccountId) {
        for (account in accounts) {
            identityRepo.upsertChainAccount(account, null, AccountRole.MEMBER, IdentityStatus.ACTIVE, account.id)
        }
    }

    fun triggerIngest(payload: DagPayload) {
        pipeline.emit(IngestResult.Inserted(payload))
    }

    fun triggerReverify(messageId: MessageId, roomId: RoomId) {
        dagEngine.emitChange(
            VerificationStateChange(messageId, roomId, VerificationState.PENDING, VerificationState.VERIFIED),
        )
    }

    fun triggerGlobal(account: AccountId) {
        globalProjector.emit(IdentityStateChange.AccountAdded(account))
    }

    /** Stored verdict/flag snapshot: the projector must never write either column. */
    fun flagSnapshot(): Map<MessageId, Pair<VerificationState, Boolean>> =
        messageRepo.byId.mapValues { (_, row) -> row.verificationState to row.ancestryComplete }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultRoomEventProjectorTest {

    @Test
    fun genesis_commit_writes_room_and_members() = runTest {
        val h = Harness()
        val room = RoomId(Uuid.random())
        h.roomRepo.ensureRoomExists(room, RoomType.UNKNOWN, "")
        h.known(ROwner, RAdmin, RMember)
        val g = h.roomEvent(room, ROwner, emptyList(), roomCreated(members = listOf(RAdmin, RMember)))
        h.store(g)
        val grant = h.roomEvent(room, ROwner, listOf(g.messageId), RoomEventPayload.AddAdmin(RAdmin))
        h.store(grant)
        h.store(h.text(room, RMember, listOf(g.messageId, grant.messageId)))
        val before = h.flagSnapshot()
        h.startIn(backgroundScope)
        runCurrent()

        // Rooms merge: provisional UNKNOWN overwritten from the defining genesis.
        assertEquals("room", h.roomRepo.rooms[room]?.name)
        assertEquals(RoomType.TEXT_CHANNEL, h.roomRepo.rooms[room]?.type)
        // Member recompute: owner slot maps to OWNER; grant applied.
        assertEquals(MemberCell(RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE), h.roomRepo.members[room to ROwner])
        assertEquals(MemberCell(RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE), h.roomRepo.members[room to RAdmin])
        assertEquals(MemberCell(RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE), h.roomRepo.members[room to RMember])
        // Baseline commit is silent except the room itself.
        assertEquals(1, h.seen.size)
        assertEquals(RoomStateChange.RoomCommitted(room, "room", RoomType.TEXT_CHANNEL), h.seen[0])
        // Regression: the projector writes zero verdicts and zero flags.
        assertEquals(before, h.flagSnapshot())
    }

    @Test
    fun admissionOf_afterTheBootSweep_isTheNodeThatMadeTheAccountAMember() = runTest {
        val h = Harness()
        val room = RoomId(Uuid.random())
        h.roomRepo.ensureRoomExists(room, RoomType.UNKNOWN, "")
        h.known(ROwner, RMember)
        val genesis = h.roomEvent(room, ROwner, emptyList(), roomCreated())
        h.store(genesis)
        val add = h.roomEvent(room, ROwner, listOf(genesis.messageId), RoomEventPayload.MemberAdd(RMember))
        h.store(add)
        val asked = async { h.projector.admissionOf(room, RMember) }
        runCurrent()
        assertFalse(asked.isCompleted, "answered before the rooms were folded")

        h.startIn(backgroundScope)

        assertEquals(add.messageId, asked.await())
        assertEquals(genesis.messageId, h.projector.admissionOf(room, ROwner))
        assertNull(h.projector.admissionOf(room, RAdmin))
    }

    @Test
    fun no_genesis_skips_commit() = runTest {
        val h = Harness()
        val room = RoomId(Uuid.random())
        h.roomRepo.ensureRoomExists(room, RoomType.UNKNOWN, "")
        h.known(ROwner)
        // Foldable content but no genesis (pre-genesis orphans fold once it lands)…
        h.store(h.text(room, ROwner, emptyList()))
        // …and a PENDING genesis is not foldable either.
        val pending = h.roomEvent(room, ROwner, emptyList(), roomCreated())
        h.store(pending, state = VerificationState.PENDING)
        h.startIn(backgroundScope)
        runCurrent()

        assertEquals(RoomType.UNKNOWN, h.roomRepo.rooms[room]?.type)
        assertTrue(h.roomRepo.members.isEmpty())
        assertTrue(h.seen.isEmpty())
    }

    @Test
    fun pending_and_incomplete_excluded_until_reverify() = runTest {
        val h = Harness()
        val room = RoomId(Uuid.random())
        h.roomRepo.ensureRoomExists(room, RoomType.UNKNOWN, "")
        h.known(ROwner, RAdmin, ROutsider)
        val g = h.roomEvent(room, ROwner, emptyList(), roomCreated(members = listOf(RAdmin)))
        h.store(g)
        // VERIFIED on its own merits but born incomplete (child of a PENDING node):
        // never chainable, excluded from the fold set.
        val add = h.roomEvent(room, ROwner, listOf(g.messageId), RoomEventPayload.MemberAdd(ROutsider))
        h.store(add, complete = false)
        h.startIn(backgroundScope)
        runCurrent()

        assertNull(h.roomRepo.members[room to ROutsider])
        assertEquals(1, h.seen.size)
        assertEquals(RoomStateChange.RoomCommitted(room, "room", RoomType.TEXT_CHANNEL), h.seen[0])
        val before = h.flagSnapshot()

        // Engine reverify up-cascade promotes the flag; the change re-triggers the fold.
        h.messageRepo.updateAncestryComplete(add.messageId, true)
        h.triggerReverify(add.messageId, room)
        runCurrent()

        assertEquals(
            MemberCell(RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            h.roomRepo.members[room to ROutsider],
        )
        assertEquals(3, h.seen.size)
        assertEquals(RoomStateChange.RoomCommitted(room, "room", RoomType.TEXT_CHANNEL), h.seen[0])
        assertEquals(
            RoomStateChange.MemberAdded(room, ROutsider, MemberAdmission(add.messageId, setOf(ROwner)), null),
            h.seen[1]
        )
        assertEquals(RoomStateChange.AccessChanged(room), h.seen[2])
        // Only the engine's own promotion changed; the projector wrote nothing.
        val after = h.flagSnapshot()
        assertEquals(before + (add.messageId to (VerificationState.VERIFIED to true)), after)
    }

    @Test
    fun pinVerdicts_adminAndMemberPins_writeAuthorizationAndEmitOnce() = runTest {
        val h = Harness()
        val room = RoomId(Uuid.random())
        h.roomRepo.ensureRoomExists(room, RoomType.UNKNOWN, "")
        h.known(ROwner, RMember)
        val g = h.roomEvent(room, ROwner, emptyList(), roomCreated(members = listOf(RMember)))
        h.store(g)
        val target = h.text(room, RMember, listOf(g.messageId))
        h.store(target)
        h.startIn(backgroundScope)
        runCurrent()
        h.seen.clear()

        val ownerPin = h.pin(room, ROwner, listOf(target.messageId), target.messageId)
        val memberPin = h.pin(room, RMember, listOf(target.messageId), target.messageId)
        h.store(ownerPin)
        h.store(memberPin)
        h.triggerIngest(memberPin)
        runCurrent()

        assertEquals(MessageAuthorization.VALID, h.messageRepo.byId[ownerPin.messageId]?.authorization)
        assertEquals(MessageAuthorization.INVALID, h.messageRepo.byId[memberPin.messageId]?.authorization)
        assertEquals(listOf<RoomStateChange>(RoomStateChange.AuthorizationChanged(room)), h.seen)

        // A re-fold with unchanged verdicts writes nothing and stays silent.
        h.seen.clear()
        h.triggerIngest(memberPin)
        runCurrent()
        assertEquals(emptyList(), h.seen)
    }

    @Test
    fun removal_flips_status_and_emits() = runTest {
        val h = Harness()
        val room = RoomId(Uuid.random())
        h.roomRepo.ensureRoomExists(room, RoomType.UNKNOWN, "")
        h.known(ROwner, RAdmin, RMember)
        val g = h.roomEvent(room, ROwner, emptyList(), roomCreated(members = listOf(RAdmin, RMember)))
        h.store(g)
        val grant = h.roomEvent(room, ROwner, listOf(g.messageId), RoomEventPayload.AddAdmin(RAdmin))
        h.store(grant)
        h.startIn(backgroundScope)
        runCurrent()
        h.seen.clear()

        val remove = h.roomEvent(
            room, ROwner, listOf(g.messageId, grant.messageId),
            RoomEventPayload.MemberRemove(RMember, null),
        )
        h.store(remove)
        h.triggerIngest(remove)
        runCurrent()

        // Rows retained on removal: the REMOVED row carries the defining removal
        // node (the removal boundary for sync serve and display).
        assertEquals(
            MemberCell(RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, remove.messageId),
            h.roomRepo.members[room to RMember],
        )
        assertEquals(2, h.seen.size)
        assertEquals(RoomStateChange.MemberRemoved(room, RMember), h.seen[0])
        assertEquals(RoomStateChange.AccessChanged(room), h.seen[1])
    }

    @Test
    fun readd_reactivates_and_emits() = runTest {
        val h = Harness()
        val room = RoomId(Uuid.random())
        h.roomRepo.ensureRoomExists(room, RoomType.UNKNOWN, "")
        h.known(ROwner, RMember)
        val g = h.roomEvent(room, ROwner, emptyList(), roomCreated(members = listOf(RMember)))
        h.store(g)
        val remove = h.roomEvent(room, ROwner, listOf(g.messageId), RoomEventPayload.MemberRemove(RMember, null))
        h.store(remove)
        h.startIn(backgroundScope)
        runCurrent()
        assertEquals(
            MemberCell(RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, remove.messageId),
            h.roomRepo.members[room to RMember],
        )
        h.seen.clear()

        val readd = h.roomEvent(
            room, ROwner, listOf(g.messageId, remove.messageId),
            RoomEventPayload.MemberAdd(RMember),
        )
        h.store(readd)
        h.triggerIngest(readd)
        runCurrent()

        assertEquals(
            MemberCell(RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            h.roomRepo.members[room to RMember],
        )
        assertEquals(2, h.seen.size)
        assertEquals(
            RoomStateChange.MemberAdded(
                room,
                RMember,
                MemberAdmission(readd.messageId, setOf(ROwner)),
                remove.messageId
            ), h.seen[0]
        )
        assertEquals(RoomStateChange.AccessChanged(room), h.seen[1])
    }

    @Test
    fun handover_emits_removal_and_owner_role() = runTest {
        val h = Harness()
        val room = RoomId(Uuid.random())
        h.roomRepo.ensureRoomExists(room, RoomType.UNKNOWN, "")
        h.known(ROwner, RAdmin)
        val g = h.roomEvent(room, ROwner, emptyList(), roomCreated(members = listOf(RAdmin)))
        h.store(g)
        h.startIn(backgroundScope)
        runCurrent()
        h.seen.clear()

        val handover = h.roomEvent(
            room, ROwner, listOf(g.messageId),
            RoomEventPayload.MemberRemove(ROwner, RAdmin),
        )
        h.store(handover)
        h.triggerIngest(handover)
        runCurrent()

        // Never OWNER on a removed row; the successor is admin + owner atomically.
        // The leaver's REMOVED row carries the handover node as its boundary.
        assertEquals(
            MemberCell(RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, handover.messageId),
            h.roomRepo.members[room to ROwner],
        )
        assertEquals(
            MemberCell(RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            h.roomRepo.members[room to RAdmin],
        )
        assertEquals(3, h.seen.size)
        assertEquals(RoomStateChange.MemberRemoved(room, ROwner), h.seen[0])
        assertEquals(RoomStateChange.MemberRoleChanged(room, RAdmin, RoomMemberRole.OWNER), h.seen[1])
        assertEquals(RoomStateChange.AccessChanged(room), h.seen[2])
    }

    @Test
    fun deferred_rows_land_on_global_commit() = runTest {
        val h = Harness()
        val room = RoomId(Uuid.random())
        h.roomRepo.ensureRoomExists(room, RoomType.UNKNOWN, "")
        // RMember unknown: the fold counts them, the commit defers the row (FK stays).
        h.known(ROwner, RAdmin)
        val g = h.roomEvent(room, ROwner, emptyList(), roomCreated(members = listOf(RAdmin, RMember)))
        h.store(g)
        h.startIn(backgroundScope)
        runCurrent()

        assertNull(h.roomRepo.members[room to RMember])
        assertEquals(1, h.seen.size)
        assertEquals(RoomStateChange.RoomCommitted(room, "room", RoomType.TEXT_CHANNEL), h.seen[0])

        // GLOBAL lands the identity; the commit trigger re-folds and the row lands.
        h.known(RMember)
        h.triggerGlobal(RMember)
        runCurrent()

        assertEquals(
            MemberCell(RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            h.roomRepo.members[room to RMember],
        )
        assertEquals(3, h.seen.size)
        assertEquals(RoomStateChange.RoomCommitted(room, "room", RoomType.TEXT_CHANNEL), h.seen[0])
        assertEquals(
            RoomStateChange.MemberAdded(room, RMember, MemberAdmission(g.messageId, setOf(ROwner)), null),
            h.seen[1]
        )
        assertEquals(RoomStateChange.AccessChanged(room), h.seen[2])
    }

    @Test
    fun ingest_trigger_folds_only_that_room() = runTest {
        val h = Harness()
        val roomA = RoomId(Uuid.random())
        val roomB = RoomId(Uuid.random())
        for (room in listOf(roomA, roomB)) {
            h.roomRepo.ensureRoomExists(room, RoomType.UNKNOWN, "")
            h.known(ROwner, RMember)
            h.store(h.roomEvent(room, ROwner, emptyList(), roomCreated(members = listOf(RMember))))
        }
        h.startIn(backgroundScope)
        runCurrent()
        h.seen.clear()

        h.known(ROutsider)
        // Chain the new event onto room A's genesis.
        val genesisA = h.messageRepo.findFoldableInRoom(roomA).single { it.payload.prevIds.isEmpty() }
        val addA = h.roomEvent(
            roomA, ROwner, listOf(genesisA.payload.messageId),
            RoomEventPayload.MemberAdd(ROutsider),
        )
        h.store(addA)
        h.triggerIngest(addA)
        runCurrent()

        assertEquals(
            listOf(
                RoomStateChange.MemberAdded(roomA, ROutsider, MemberAdmission(addA.messageId, setOf(ROwner)), null),
                RoomStateChange.AccessChanged(roomA),
            ),
            h.seen,
        )
        assertNull(h.roomRepo.members[roomB to ROutsider])
    }

    @Test
    fun global_room_triggers_are_ignored() = runTest {
        val h = Harness()
        h.startIn(backgroundScope)
        runCurrent()
        h.seen.clear()

        val global = h.roomEvent(RoomId.GLOBAL, ROwner, emptyList(), roomCreated())
        h.triggerIngest(global)
        h.triggerReverify(global.messageId, RoomId.GLOBAL)
        runCurrent()

        assertTrue(h.seen.isEmpty())
    }

    private fun eventOf(payload: DagPayload): RoomEventPayload = (payload as DagPayload.RoomEvent).decodeEvent()


    @Test
    fun genesis_settingsAndBans_areCommitted() = runTest {
        val h = Harness()
        val created = RoomEventPayload.RoomCreated(
            listOf(RMember), "room", RoomType.TEXT_CHANNEL, null,
            settings = listOf(SettingEntry(SettingKeys.DEFAULT_BITS, AccessBits.of(setOf(AccessBit.WRITE)).toHex())),
            bans = listOf(ROutsider),
        )
        val room = h.bootedRoom(listOf(RMember), backgroundScope, created)
        runCurrent()

        assertEquals(setOf(AccessBit.WRITE), h.roomRepo.settings.defaultBits)
        assertEquals(RoomMemberStatus.BANNED, h.roomRepo.members[room to ROutsider]?.status)
        // A banned row that never was ACTIVE announces nothing.
        assertEquals(
            listOf<RoomStateChange>(RoomStateChange.RoomCommitted(room, "room", RoomType.TEXT_CHANNEL)),
            h.seen
        )
    }

    @Test
    fun publishSetAccess_commitsExtraBitsAndSignalsAccessChanged() = runTest {
        val h = Harness()
        val room = h.bootedRoom(listOf(RMember), backgroundScope)
        runCurrent()
        h.seen.clear()
        val cause = MessageId(Uuid.random())

        val id = h.projector.publishSetAccess(room, RMember, setOf(AccessBit.PIN), cause)

        val row = h.roomRepo.rows.getValue(room to RMember)
        assertEquals(setOf(AccessBit.PIN), row.extraBits)
        assertTrue(AccessBit.PIN in row.accessBits)
        assertEquals(cause, row.causeNodeId)
        assertEquals(listOf<RoomStateChange>(RoomStateChange.AccessChanged(room)), h.seen)
        val event = eventOf(h.messageRepo.byId.getValue(id).payload) as RoomEventPayload.SetAccess
        assertEquals(RMember, event.target)
        assertEquals(cause, event.cause)
    }

    @Test
    fun publishMemberInvite_commitsInvitedRow_withoutPushingToTheInvitee() = runTest {
        val h = Harness()
        val room = h.bootedRoom(listOf(RAdmin), backgroundScope)
        runCurrent()
        h.seen.clear()
        val cause = MessageId(Uuid.random())

        val id = h.projector.publishMemberInvite(room, ROutsider, cause)

        assertEquals(RoomMemberStatus.INVITED, h.roomRepo.members[room to ROutsider]?.status)
        assertTrue(h.router.sent.none { it.first == ROutsider })
        assertTrue(h.router.sent.any { it.first == RAdmin && it.second.messageId == id })
        assertEquals(cause, (eventOf(h.messageRepo.byId.getValue(id).payload) as RoomEventPayload.MemberInvite).cause)
        assertTrue(h.seen.none { it is RoomStateChange.MemberAdded || it is RoomStateChange.MemberRemoved })
    }

    @Test
    fun publishRelation_block_removesTheOtherAccountAndPushesOnlyToOwnDevices() = runTest {
        val h = Harness()
        val pair = listOf(ROwner, RMember).sortedBy { it.id }
        val room = h.bootedRoom(pair, backgroundScope, RoomEventPayload.RoomCreated(pair, "", RoomType.DIRECT, null))
        runCurrent()
        h.seen.clear()

        val id = h.projector.publishRelation(room, RelationValue.BLOCKED)

        val row = h.roomRepo.rows.getValue(room to RMember)
        assertEquals(RoomMemberStatus.REMOVED, row.status)
        assertEquals(id, row.removalNodeId)
        assertEquals(PairRelation.NONE.copy(cause = id), h.foldStore.relations[room])
        assertTrue(h.router.sent.none { it.first == RMember })
        assertTrue(h.seen.contains(RoomStateChange.MemberRemoved(room, RMember)))
        assertTrue(h.seen.contains(RoomStateChange.RelationChanged(room)))
    }

    @Test
    fun publishRelation_request_commitsTheRelationAndPushesToTheOther() = runTest {
        val h = Harness()
        val pair = listOf(ROwner, RMember).sortedBy { it.id }
        val room = h.bootedRoom(pair, backgroundScope, RoomEventPayload.RoomCreated(pair, "", RoomType.DIRECT, null))
        runCurrent()
        assertEquals(PairRelation.NONE, h.foldStore.relations[room])
        h.seen.clear()

        val id = h.projector.publishRelation(room, RelationValue.FRIEND)

        assertEquals(RelationState.REQUESTED, h.foldStore.relations[room]?.state)
        assertEquals(ROwner, h.foldStore.relations[room]?.requester)
        assertTrue(h.router.sent.any { it.first == RMember && it.second.messageId == id })
        assertEquals(listOf<RoomStateChange>(RoomStateChange.RelationChanged(room)), h.seen)
    }

    @Test
    fun publishMemberBan_commitsBannedRow_andPushesTheNodeToTheTarget() = runTest {
        val h = Harness()
        val room = h.bootedRoom(listOf(RMember), backgroundScope)
        runCurrent()
        h.seen.clear()

        val id = h.projector.publishMemberBan(room, RMember)

        val row = h.roomRepo.rows.getValue(room to RMember)
        assertEquals(RoomMemberStatus.BANNED, row.status)
        assertEquals(id, row.removalNodeId)
        assertTrue(h.router.sent.any { it.first == RMember && it.second.messageId == id })
        assertTrue(h.seen.contains(RoomStateChange.MemberRemoved(room, RMember)))
        assertTrue(h.seen.contains(RoomStateChange.AccessChanged(room)))
    }

    @Test
    fun publishHelpers_appendTheirEventWithTheCause() = runTest {
        val h = Harness()
        val room = h.bootedRoom(listOf(RMember), backgroundScope)
        runCurrent()
        val cause = MessageId(Uuid.random())

        val events = listOf(
            h.projector.publishMemberAdd(room, ROutsider, cause),
            h.projector.publishAddAdmin(room, RMember, cause),
            h.projector.publishRemoveAdmin(room, RMember, cause),
            h.projector.publishMemberRemove(room, ROutsider, null, cause),
            h.projector.publishMemberUnban(room, ROutsider, cause),
            h.projector.publishSetting(room, SettingEntry(SettingKeys.ARCHIVED, SettingKeys.ARCHIVED_TRUE), cause),
        ).map { eventOf(h.messageRepo.byId.getValue(it).payload) }

        assertEquals(RoomEventPayload.MemberAdd(ROutsider, cause), events[0])
        assertEquals(RoomEventPayload.AddAdmin(RMember, cause), events[1])
        assertEquals(RoomEventPayload.RemoveAdmin(RMember, cause), events[2])
        assertEquals(RoomEventPayload.MemberRemove(ROutsider, null, cause), events[3])
        assertEquals(RoomEventPayload.MemberUnban(ROutsider, cause), events[4])
        assertEquals(RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, SettingKeys.ARCHIVED_TRUE, cause), events[5])
    }

    @Test
    fun publishMemberJoin_pushesTheNodeToTheCandidatesAsAnOrphan() = runTest {
        val h = Harness()
        h.known(ROwner, RAdmin, RMember)
        val room = RoomId(Uuid.random())
        h.roomRepo.ensureRoomExists(room, RoomType.UNKNOWN, "")
        val parents = listOf(MessageId(Uuid.random()), MessageId(Uuid.random()))

        val id = h.projector.publishMemberJoin(room, parents, setOf(RAdmin, RMember))

        val stored = h.messageRepo.byId.getValue(id)
        assertTrue(stored.isOrphaned)
        assertEquals(parents, stored.payload.prevIds)
        assertEquals(
            setOf(RAdmin, RMember),
            h.router.sent.filter { it.second.messageId == id }.map { it.first }.toSet()
        )
        // The orphan has no genesis: nothing is committed.
        assertNull(h.roomRepo.rooms[room]?.takeIf { it.type != RoomType.UNKNOWN })
    }

    @Test
    fun publishMemberJoin_published_emitsTheJoinOnPublishedJoins() = runTest {
        val h = Harness()
        h.known(ROwner, RAdmin, RMember)
        val room = RoomId(Uuid.random())
        h.roomRepo.ensureRoomExists(room, RoomType.UNKNOWN, "")
        val parents = listOf(MessageId(Uuid.random()))
        val emitted = mutableListOf<PublishedJoin>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) { h.projector.publishedJoins.toList(emitted) }

        h.projector.publishMemberJoin(room, parents, setOf(RAdmin, RMember))

        assertEquals(listOf(PublishedJoin(room, parents, setOf(RAdmin, RMember))), emitted)
        collector.cancel()
    }

    @Test
    fun publishMemberJoin_moreCandidatesThanTheWireHolds_capsThePushAndTheEmittedJoin() = runTest {
        val h = Harness()
        val room = RoomId(Uuid.random())
        h.roomRepo.ensureRoomExists(room, RoomType.UNKNOWN, "")
        val candidates = (0 until MAX_WIRE_ID_LIST + 5).map { AccountId("candidate-$it") }.toSet()
        val emitted = mutableListOf<PublishedJoin>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) { h.projector.publishedJoins.toList(emitted) }

        h.projector.publishMemberJoin(room, listOf(MessageId(Uuid.random())), candidates)

        assertEquals(candidates.take(MAX_WIRE_ID_LIST).toSet(), emitted.single().candidates)
        collector.cancel()
    }

    private fun avatar(name: String) = MediaEntry(
        MetadataBounds.AVATAR_KEY,
        MediaRef(fileIdOfName(name), "image/png", 10, null),
    )

    @Test
    fun controlRoom_commitsCatalogAndMetadataPerSubject() = runTest {
        val h = Harness()
        val space = RoomId(Uuid.random())
        val linked = RoomId(Uuid.random())
        h.roomRepo.ensureRoomExists(space, RoomType.UNKNOWN, "")
        h.known(ROwner, RAdmin)
        val genesis = h.roomEvent(
            space, ROwner, emptyList(),
            RoomEventPayload.RoomCreated(listOf(RAdmin), "space", RoomType.SPACE_CONTROL, null),
        )
        h.store(genesis)
        val meta = h.roomEvent(
            space, ROwner, listOf(genesis.messageId),
            RoomEventPayload.SpaceMetadataSet(
                listOf(MetadataEntry(MetadataBounds.NAME_KEY, "Space"), MetadataEntry("topic", "t")),
                listOf(avatar("space")),
            ),
        )
        h.store(meta)
        val link = h.roomEvent(
            space, ROwner, listOf(meta.messageId),
            RoomEventPayload.SpaceRoomLink(linked, RoomType.TEXT_CHANNEL),
        )
        h.store(link)
        h.store(
            h.roomEvent(
                space, ROwner, listOf(link.messageId),
                RoomEventPayload.SpaceRoomMetadataSet(
                    linked, listOf(MetadataEntry(MetadataBounds.NAME_KEY, "general")), listOf(avatar("general")),
                ),
            ),
        )
        h.startIn(backgroundScope)
        runCurrent()

        val spaceId = SpaceId(space)
        assertEquals(RoomType.SPACE_CONTROL, h.roomRepo.rooms[space]?.type)
        assertEquals(mapOf(linked to RoomType.TEXT_CHANNEL), h.spaceRepo.catalogs.getValue(spaceId).links)
        assertEquals(
            setOf("name", "topic"),
            h.metadataRepo.entriesOf(MetadataSubject.Space(spaceId), space).map { it.key }.toSet(),
        )
        val spaceMedia = h.metadataRepo.mediaOf(MetadataSubject.Space(spaceId), space).single()
        assertEquals(space, spaceMedia.scopeRoom)
        assertEquals(
            listOf(MetadataEntry("name", "general")),
            h.metadataRepo.entriesOf(MetadataSubject.Room(linked), space),
        )
        assertEquals(space, h.metadataRepo.mediaOf(MetadataSubject.Room(linked), space).single().scopeRoom)
        // The boot baseline is silent.
        assertEquals(
            listOf<RoomStateChange>(RoomStateChange.RoomCommitted(space, "space", RoomType.SPACE_CONTROL)),
            h.seen
        )

        // A later metadata publish changes the space.
        h.seen.clear()
        h.projector.publishSpaceMetadata(spaceId, listOf(MetadataEntry("topic", null)), emptyList())
        assertEquals(listOf("name"), h.metadataRepo.entriesOf(MetadataSubject.Space(spaceId), space).map { it.key })
        assertTrue(h.seen.contains(RoomStateChange.SpaceChanged(spaceId)))
    }

    @Test
    fun controlRoom_commitsRolesAssignmentsAndRoleMetadata_andDropsADeletedRolesMetadata() = runTest {
        val h = Harness()
        val space = RoomId(Uuid.random())
        val role = RoleId(Uuid.random())
        h.roomRepo.ensureRoomExists(space, RoomType.UNKNOWN, "")
        h.known(ROwner)
        val genesis = h.roomEvent(
            space, ROwner, emptyList(),
            RoomEventPayload.RoomCreated(emptyList(), "space", RoomType.SPACE_CONTROL, null),
        )
        h.store(genesis)
        val created = h.roomEvent(
            space, ROwner, listOf(genesis.messageId),
            RoomEventPayload.RoleCreated(role, listOf(MetadataEntry(MetadataBounds.NAME_KEY, "Staff"))),
        )
        h.store(created)
        h.store(
            h.roomEvent(space, ROwner, listOf(created.messageId), RoomEventPayload.RoleAssign(ROwner, role)),
        )
        h.startIn(backgroundScope)
        runCurrent()

        val spaceId = SpaceId(space)
        val catalog = h.spaceRepo.catalogs.getValue(spaceId)
        assertEquals(listOf(role), catalog.roles)
        assertEquals(mapOf(ROwner to setOf(role)), catalog.assignments)
        assertEquals(
            listOf(MetadataEntry(MetadataBounds.NAME_KEY, "Staff")),
            h.metadataRepo.entriesOf(MetadataSubject.Role(role), space),
        )

        h.projector.publishRoleDeleted(spaceId, role)

        val after = h.spaceRepo.catalogs.getValue(spaceId)
        assertEquals(emptyList(), after.roles)
        assertEquals(emptyMap(), after.assignments)
        assertEquals(emptyList(), h.metadataRepo.entriesOf(MetadataSubject.Role(role), space))
    }

    @Test
    fun publishSpaceMetadata_pushesChangedHotMediaToTheControlRoomMembers() = runTest {
        val h = Harness()
        val space = h.bootedRoom(
            listOf(RAdmin), backgroundScope,
            RoomEventPayload.RoomCreated(listOf(RAdmin), "space", RoomType.SPACE_CONTROL, null),
        )
        runCurrent()
        val entry = avatar("pushed")
        // A control room ignores adds: the admin joins on an invite.
        val invite = h.projector.publishMemberInvite(space, RAdmin)
        val join = h.roomEvent(space, RAdmin, listOf(invite), RoomEventPayload.MemberJoin())
        h.store(join)
        h.triggerIngest(join)
        runCurrent()

        h.projector.publishSpaceMetadata(SpaceId(space), emptyList(), listOf(entry))

        assertEquals(listOf(requireNotNull(entry.ref).fileId to RAdmin), h.attachments.pushes)
    }

    @Test
    fun publishSpaceCreated_createsAControlRoomWithTheAuthorAsOnlyMember() = runTest {
        val h = Harness()
        h.known(ROwner)
        h.startIn(backgroundScope)
        runCurrent()

        val spaceId = h.projector.publishSpaceCreated("My space")

        assertEquals(RoomType.SPACE_CONTROL, h.roomRepo.rooms[spaceId.roomId]?.type)
        assertEquals(listOf(ROwner), h.roomRepo.membersOfRoom(spaceId.roomId))
        assertTrue(h.spaceRepo.catalogs.containsKey(spaceId))
    }
}
