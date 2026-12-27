package org.yapyap.orchestrator.fold.room

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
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
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.store.PairRelation
import org.yapyap.orchestrator.store.RelationState
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.StoredMessage
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccessBits
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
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
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MetadataBounds
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingEntry
import org.yapyap.protocol.envelopes.SettingKeys
import org.yapyap.routing.message.FakeInboundMessagePipeline
import org.yapyap.testfixtures.FakeDagEngine
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.NoDirectRooms
import org.yapyap.testfixtures.NoopGlobalEventProjector
import org.yapyap.testfixtures.RecordingMessageCarrier
import org.yapyap.testfixtures.RecordingOutgoingAttachments
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.fileIdOfName
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/**
 * Projector tests (§9, projector level): the adapter + commit around the fuzz-pinned core, on the app's real stores —
 * genesis merge, member recompute (REMOVED retained, re-add reactivates), deferral for unknown accounts, re-fold
 * triggers, the no-genesis skip, and the zero verdict/flag-write regression. Histories are written with [RoomWorld] and
 * stored with the engine's verdicts and flags, no crypto involved.
 */
private val ROwner = AccountId("rp-owner")
private val RAdmin = AccountId("rp-admin")
private val RMember = AccountId("rp-member")
private val ROutsider = AccountId("rp-outsider")
private val RDevice = PeerId("rp-device")

/** A room's history that begins with [ROwner]'s genesis. */
private fun history(
    members: List<AccountId> = emptyList(),
    type: RoomType = RoomType.TEXT_CHANNEL,
    name: String = "room",
): RoomWorld = RoomWorld().also { it.genesis(ROwner, members, roomType = type, name = name) }

private fun directHistory(other: AccountId): RoomWorld =
    history(listOf(ROwner, other).sortedBy { it.id }, type = RoomType.DIRECT, name = "")

/** The columns of a member row that most tests are about. */
private data class MemberCell(
    val role: RoomMemberRole,
    val status: RoomMemberStatus,
    val removalNodeId: MessageId? = null,
)

/**
 * Engine double that stores what the projector appends, authored by [ROwner]: chained nodes hang off the room
 * frontier, a join keeps the parents it is given and is stored as an orphan.
 */
private class StoringDagEngine(
    private val stores: TestStores,
    private val fake: FakeDagEngine = FakeDagEngine(),
) : DagEngine by fake {
    private var tick = 5_000L

    fun emitChange(change: VerificationStateChange) = fake.emit(change)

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

    private suspend fun insert(payload: DagPayload, orphaned: Boolean = false) {
        stores.rooms.ensureRoomExists(payload.roomId, RoomType.UNKNOWN, "")
        stores.messages.insert(payload, orphaned, !orphaned, VerificationState.VERIFIED)
    }

    override suspend fun append(roomId: RoomId, draft: MessageDraft): DagPayload {
        val prev = stores.messages.findRoomFrontier(roomId).map { it.payload.messageId }
        val event = (draft as MessageDraft.RoomEvent).event
        return payloadOf(roomId, prev, event).also { insert(it) }
    }

    override suspend fun createRoom(draft: RoomCreatedDraft): DagPayload.RoomEvent {
        val event = RoomEventPayload.RoomCreated(
            draft.memberAccountIds.toList(), draft.roomName, draft.roomType, draft.spaceId,
            draft.owner, draft.settings, draft.bans,
        )
        return payloadOf(RoomId(Uuid.random()), emptyList(), event).also { insert(it) }
    }

    override suspend fun appendJoin(roomId: RoomId, parents: List<MessageId>): DagPayload.RoomEvent {
        val payload = payloadOf(roomId, parents, RoomEventPayload.MemberJoin())
        insert(payload, orphaned = parents.any { stores.messages.findById(it) == null })
        return payload
    }
}

private class EmittingGlobalProjector : NoopGlobalEventProjector() {
    override val stateChanges = MutableSharedFlow<IdentityStateChange>(extraBufferCapacity = 64)
}

private class Harness(val stores: TestStores) {
    val pipeline = FakeInboundMessagePipeline()
    val dagEngine = StoringDagEngine(stores)
    val attachments = RecordingOutgoingAttachments()
    val localIdentity = FakeIdentities(localDeviceId = RDevice, localAccountId = ROwner)
    val globalProjector = EmittingGlobalProjector()
    val router = RecordingMessageCarrier()
    val seen = mutableListOf<RoomStateChange>()
    val projector = DefaultRoomEventProjector(
        pipeline = pipeline,
        dagEngine = dagEngine,
        globalEventProjector = globalProjector,
        messageRepository = stores.messages,
        roomRepository = stores.rooms,
        foldStore = stores.roomFold,
        identityReader = stores.identity,
        localIdentity = localIdentity,
        cryptoProvider = DefaultCryptoProvider(),
        messageCarrier = router,
        mediaPush = MediaPush(attachments, stores.rooms, localIdentity),
        config = MutableStateFlow(OrchestratorConfig()),
        directRooms = NoDirectRooms,
    )
    private val stored = LinkedHashMap<MessageId, DagPayload>()
    private val pinTargets = HashMap<MessageId, MessageId>()

    fun startIn(scope: CoroutineScope) {
        // Subscribe first: a replay=0 flow drops emissions with zero collectors,
        // and the boot sweep commits (unlike the global tier's silent baseline).
        scope.launch { projector.stateChanges.collect { seen.add(it) } }
        projector.start(scope)
    }

    /** Simulates a GLOBAL commit landing identity (the deferral counterpart). */
    suspend fun known(vararg accounts: AccountId) {
        for (account in accounts) {
            stores.identity.upsertChainAccount(account, null, AccountRole.MEMBER, IdentityStatus.ACTIVE, account.id)
        }
    }

    /** A pin of [target] in [world]. */
    fun pin(world: RoomWorld, author: AccountId, parents: List<MessageId>, target: MessageId): MessageId =
        world.emit(author, null, parents, pin = true).also { pinTargets[it] = target }

    /** Stores one node of [world] as ingest would, with the engine's [state] and ancestry flag. */
    suspend fun store(
        roomId: RoomId,
        world: RoomWorld,
        id: MessageId,
        complete: Boolean = true,
        state: VerificationState = VerificationState.VERIFIED,
    ) {
        val payload = payloadOf(roomId, world, id)
        stores.rooms.ensureRoomExists(roomId, RoomType.UNKNOWN, "")
        stores.messages.insert(payload, false, complete, state)
        stored[id] = payload
    }

    /** Stores the nodes of [world] not stored yet. */
    suspend fun load(world: RoomWorld, roomId: RoomId = RoomId(Uuid.random())): RoomId {
        stores.rooms.ensureRoomExists(roomId, RoomType.UNKNOWN, "")
        for (id in world.order) if (id !in stored) store(roomId, world, id)
        return roomId
    }

    /** A booted room with the history of [world] and every account of these tests known. */
    suspend fun booted(scope: CoroutineScope, world: RoomWorld): RoomId {
        known(ROwner, RAdmin, RMember, ROutsider)
        val room = load(world)
        startIn(scope)
        return room
    }

    /** Stores the new node [id] and tells the projector it was ingested. */
    suspend fun deliver(roomId: RoomId, world: RoomWorld, id: MessageId) {
        load(world, roomId)
        ingested(id)
    }

    fun ingested(id: MessageId) {
        pipeline.emit(IngestResult.Inserted(stored.getValue(id)))
    }

    fun reverified(roomId: RoomId, messageId: MessageId) {
        dagEngine.emitChange(
            VerificationStateChange(messageId, roomId, VerificationState.PENDING, VerificationState.VERIFIED),
        )
    }

    suspend fun cell(roomId: RoomId, account: AccountId): MemberCell? =
        stores.rooms.memberRowOf(roomId, account)?.let { MemberCell(it.role, it.status, it.removalNodeId) }

    suspend fun row(roomId: RoomId, account: AccountId): RoomMember =
        assertNotNull(stores.rooms.memberRowOf(roomId, account))

    suspend fun relation(roomId: RoomId): PairRelation =
        stores.rooms.directStandings(ROwner).single { it.roomId == roomId }.relation

    suspend fun storedRow(id: MessageId): StoredMessage = assertNotNull(stores.messages.findById(id))

    suspend fun event(id: MessageId): RoomEventPayload = (storedRow(id).payload as DagPayload.RoomEvent).decodeEvent()

    /** The stored verdict and flag of every loaded node: the projector must never write either. */
    suspend fun flagSnapshot(): Map<MessageId, Pair<VerificationState, Boolean>> =
        stored.keys.associateWith { id -> storedRow(id).let { it.verificationState to it.ancestryComplete } }

    private fun payloadOf(roomId: RoomId, world: RoomWorld, id: MessageId): DagPayload {
        val node = world.nodes.getValue(id)
        val prevIds = world.parentsOf(id)
        val event = node.event
        val signature = byteArrayOf(0x01)
        return when {
            event != null -> DagPayload.RoomEvent(
                id, roomId, node.authorAccountId, RDevice, prevIds, node.createdAt, event.encode(),
                authorSignature = signature,
            )

            node.pin -> DagPayload.Pin(
                id, roomId, node.authorAccountId, RDevice, prevIds, node.createdAt, pinTargets.getValue(id),
                MarkOp.ADD, authorSignature = signature,
            )

            else -> DagPayload.Text(
                messageId = id,
                roomId = roomId,
                senderAccountId = node.authorAccountId,
                authorDeviceId = RDevice,
                prevIds = prevIds,
                createdAt = node.createdAt,
                text = "hello",
                authorSignature = signature,
            )
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultRoomEventProjectorTest {

    private val stores = TestStores()
    private val h = Harness(stores)

    @AfterTest
    fun closeStores() = stores.close()

    @Test
    fun genesis_commit_writes_room_and_members() = runTest {
        h.known(ROwner, RAdmin, RMember)
        val w = history(members = listOf(RAdmin, RMember))
        w.emit(ROwner, RoomEventPayload.AddAdmin(RAdmin))
        w.emit(RMember, null)
        val room = h.load(w)
        val before = h.flagSnapshot()
        h.startIn(backgroundScope)
        runCurrent()

        // Rooms merge: provisional UNKNOWN overwritten from the defining genesis.
        assertEquals("room", h.stores.rooms.roomOf(room)?.name)
        assertEquals(RoomType.TEXT_CHANNEL, h.stores.rooms.roomOf(room)?.type)
        // Member recompute: owner slot maps to OWNER; grant applied.
        assertEquals(MemberCell(RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE), h.cell(room, ROwner))
        assertEquals(MemberCell(RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE), h.cell(room, RAdmin))
        assertEquals(MemberCell(RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE), h.cell(room, RMember))
        // Baseline commit is silent except the room itself.
        assertEquals(
            listOf<RoomStateChange>(RoomStateChange.RoomCommitted(room, "room", RoomType.TEXT_CHANNEL)),
            h.seen,
        )
        // Regression: the projector writes zero verdicts and zero flags.
        assertEquals(before, h.flagSnapshot())
    }

    @Test
    fun admissionOf_afterTheBootSweep_isTheNodeThatMadeTheAccountAMember() = runTest {
        h.known(ROwner, RMember)
        val w = history()
        val add = w.emit(ROwner, RoomEventPayload.MemberAdd(RMember))
        val room = h.load(w)
        val asked = async { h.projector.admissionOf(room, RMember) }
        runCurrent()
        assertFalse(asked.isCompleted, "answered before the rooms were folded")

        h.startIn(backgroundScope)

        assertEquals(add, asked.await())
        assertEquals(w.genesisId, h.projector.admissionOf(room, ROwner))
        assertNull(h.projector.admissionOf(room, RAdmin))
    }

    @Test
    fun no_genesis_skips_commit() = runTest {
        h.known(ROwner)
        val room = RoomId(Uuid.random())
        // Foldable content but no genesis (pre-genesis orphans fold once it lands)…
        val text = RoomWorld()
        h.store(room, text, text.emit(ROwner, null, emptyList()))
        // …and a PENDING genesis is not foldable either.
        val pending = history()
        h.store(room, pending, pending.genesisId, state = VerificationState.PENDING)
        h.startIn(backgroundScope)
        runCurrent()

        assertEquals(RoomType.UNKNOWN, h.stores.rooms.roomOf(room)?.type)
        assertEquals(emptyList(), h.stores.rooms.memberStatusesOfRoom(room))
        assertTrue(h.seen.isEmpty())
    }

    @Test
    fun pending_and_incomplete_excluded_until_reverify() = runTest {
        h.known(ROwner, RAdmin, ROutsider)
        val room = RoomId(Uuid.random())
        val w = history(members = listOf(RAdmin))
        // VERIFIED on its own merits but born incomplete (child of a PENDING node):
        // never chainable, excluded from the fold set.
        val add = w.emit(ROwner, RoomEventPayload.MemberAdd(ROutsider))
        h.store(room, w, w.genesisId)
        h.store(room, w, add, complete = false)
        h.startIn(backgroundScope)
        runCurrent()

        assertNull(h.cell(room, ROutsider))
        val committed = RoomStateChange.RoomCommitted(room, "room", RoomType.TEXT_CHANNEL)
        assertEquals(listOf<RoomStateChange>(committed), h.seen)
        val before = h.flagSnapshot()

        // Engine reverify up-cascade promotes the flag; the change re-triggers the fold.
        h.stores.messages.updateAncestryComplete(add, true)
        h.reverified(room, add)
        runCurrent()

        assertEquals(MemberCell(RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE), h.cell(room, ROutsider))
        assertEquals(
            listOf(
                committed,
                RoomStateChange.MemberAdded(room, ROutsider, MemberAdmission(add, setOf(ROwner)), null),
                RoomStateChange.AccessChanged(room),
            ),
            h.seen,
        )
        // Only the engine's own promotion changed; the projector wrote nothing.
        assertEquals(before + (add to (VerificationState.VERIFIED to true)), h.flagSnapshot())
    }

    @Test
    fun pinVerdicts_adminAndMemberPins_writeAuthorizationAndEmitOnce() = runTest {
        h.known(ROwner, RMember)
        val w = history(members = listOf(RMember))
        val target = w.emit(RMember, null)
        val room = h.load(w)
        h.startIn(backgroundScope)
        runCurrent()
        h.seen.clear()

        val ownerPin = h.pin(w, ROwner, listOf(target), target)
        val memberPin = h.pin(w, RMember, listOf(target), target)
        h.deliver(room, w, memberPin)
        runCurrent()

        assertEquals(MessageAuthorization.VALID, h.storedRow(ownerPin).authorization)
        assertEquals(MessageAuthorization.INVALID, h.storedRow(memberPin).authorization)
        assertEquals(listOf<RoomStateChange>(RoomStateChange.AuthorizationChanged(room)), h.seen)

        // A re-fold with unchanged verdicts writes nothing and stays silent.
        h.seen.clear()
        h.ingested(memberPin)
        runCurrent()
        assertEquals(emptyList(), h.seen)
    }

    @Test
    fun removal_flips_status_and_emits() = runTest {
        h.known(ROwner, RAdmin, RMember)
        val w = history(members = listOf(RAdmin, RMember))
        w.emit(ROwner, RoomEventPayload.AddAdmin(RAdmin))
        val room = h.load(w)
        h.startIn(backgroundScope)
        runCurrent()
        h.seen.clear()

        val remove = w.emit(ROwner, RoomEventPayload.MemberRemove(RMember, null))
        h.deliver(room, w, remove)
        runCurrent()

        // Rows retained on removal: the REMOVED row carries the defining removal
        // node (the removal boundary for sync serve and display).
        assertEquals(MemberCell(RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, remove), h.cell(room, RMember))
        assertEquals(
            listOf(RoomStateChange.MemberRemoved(room, RMember), RoomStateChange.AccessChanged(room)),
            h.seen,
        )
    }

    @Test
    fun readd_reactivates_and_emits() = runTest {
        h.known(ROwner, RMember)
        val w = history(members = listOf(RMember))
        val remove = w.emit(ROwner, RoomEventPayload.MemberRemove(RMember, null))
        val room = h.load(w)
        h.startIn(backgroundScope)
        runCurrent()
        assertEquals(MemberCell(RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, remove), h.cell(room, RMember))
        h.seen.clear()

        val readd = w.emit(ROwner, RoomEventPayload.MemberAdd(RMember))
        h.deliver(room, w, readd)
        runCurrent()

        assertEquals(MemberCell(RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE), h.cell(room, RMember))
        assertEquals(
            listOf(
                RoomStateChange.MemberAdded(room, RMember, MemberAdmission(readd, setOf(ROwner)), remove),
                RoomStateChange.AccessChanged(room),
            ),
            h.seen,
        )
    }

    @Test
    fun handover_emits_removal_and_owner_role() = runTest {
        h.known(ROwner, RAdmin)
        val w = history(members = listOf(RAdmin))
        val room = h.load(w)
        h.startIn(backgroundScope)
        runCurrent()
        h.seen.clear()

        val handover = w.emit(ROwner, RoomEventPayload.MemberRemove(ROwner, RAdmin))
        h.deliver(room, w, handover)
        runCurrent()

        // Never OWNER on a removed row; the successor is admin + owner atomically.
        // The leaver's REMOVED row carries the handover node as its boundary.
        assertEquals(MemberCell(RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, handover), h.cell(room, ROwner))
        assertEquals(MemberCell(RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE), h.cell(room, RAdmin))
        assertEquals(
            listOf(
                RoomStateChange.MemberRemoved(room, ROwner),
                RoomStateChange.MemberRoleChanged(room, RAdmin, RoomMemberRole.OWNER),
                RoomStateChange.AccessChanged(room),
            ),
            h.seen,
        )
    }

    @Test
    fun deferred_rows_land_on_global_commit() = runTest {
        // RMember unknown: the fold counts them, the commit defers the row (FK stays).
        h.known(ROwner, RAdmin)
        val w = history(members = listOf(RAdmin, RMember))
        val room = h.load(w)
        h.startIn(backgroundScope)
        runCurrent()

        assertNull(h.cell(room, RMember))
        val committed = RoomStateChange.RoomCommitted(room, "room", RoomType.TEXT_CHANNEL)
        assertEquals(listOf<RoomStateChange>(committed), h.seen)

        // GLOBAL lands the identity; the commit trigger re-folds and the row lands.
        h.known(RMember)
        h.globalProjector.stateChanges.emit(IdentityStateChange.AccountAdded(RMember))
        runCurrent()

        assertEquals(MemberCell(RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE), h.cell(room, RMember))
        assertEquals(
            listOf(
                committed,
                RoomStateChange.MemberAdded(room, RMember, MemberAdmission(w.genesisId, setOf(ROwner)), null),
                RoomStateChange.AccessChanged(room),
            ),
            h.seen,
        )
    }

    @Test
    fun ingest_trigger_folds_only_that_room() = runTest {
        h.known(ROwner, RMember)
        val worldA = history(members = listOf(RMember))
        val roomA = h.load(worldA)
        val worldB = history(members = listOf(RMember))
        val roomB = h.load(worldB)
        h.startIn(backgroundScope)
        runCurrent()
        h.seen.clear()

        h.known(ROutsider)
        val addA = worldA.emit(ROwner, RoomEventPayload.MemberAdd(ROutsider))
        h.deliver(roomA, worldA, addA)
        runCurrent()

        assertEquals(
            listOf(
                RoomStateChange.MemberAdded(roomA, ROutsider, MemberAdmission(addA, setOf(ROwner)), null),
                RoomStateChange.AccessChanged(roomA),
            ),
            h.seen,
        )
        assertNull(h.cell(roomB, ROutsider))
    }

    @Test
    fun global_room_triggers_are_ignored() = runTest {
        h.startIn(backgroundScope)
        runCurrent()
        h.seen.clear()
        // A history that would fold in any chat room: the GLOBAL room is the global projector's.
        h.known(ROwner)
        val w = history()
        h.deliver(RoomId.GLOBAL, w, w.genesisId)
        h.reverified(RoomId.GLOBAL, w.genesisId)
        runCurrent()

        assertTrue(h.seen.isEmpty())
        assertNull(h.cell(RoomId.GLOBAL, ROwner))
        assertEquals(RoomType.GLOBAL_CONTROL, h.stores.rooms.roomOf(RoomId.GLOBAL)?.type)
    }

    @Test
    fun genesis_settingsAndBans_areCommitted() = runTest {
        val w = RoomWorld()
        w.genesis(
            ROwner,
            listOf(RMember),
            settings = listOf(SettingEntry(SettingKeys.DEFAULT_BITS, AccessBits.of(setOf(AccessBit.WRITE)).toHex())),
            bans = listOf(ROutsider),
        )
        val room = h.booted(backgroundScope, w)
        runCurrent()

        assertEquals(setOf(AccessBit.WRITE), h.stores.rooms.roomOf(room)?.settings?.defaultBits)
        assertEquals(RoomMemberStatus.BANNED, h.cell(room, ROutsider)?.status)
        // A banned row that never was ACTIVE announces nothing.
        assertEquals(
            listOf<RoomStateChange>(RoomStateChange.RoomCommitted(room, "room", RoomType.TEXT_CHANNEL)),
            h.seen,
        )
    }

    @Test
    fun publishSetAccess_commitsExtraBitsAndSignalsAccessChanged() = runTest {
        val room = h.booted(backgroundScope, history(listOf(RMember)))
        runCurrent()
        h.seen.clear()
        val cause = MessageId(Uuid.random())

        val id = h.projector.publishSetAccess(room, RMember, setOf(AccessBit.PIN), cause)

        val row = h.row(room, RMember)
        assertEquals(setOf(AccessBit.PIN), row.extraBits)
        assertTrue(AccessBit.PIN in row.accessBits)
        assertEquals(cause, row.causeNodeId)
        assertEquals(listOf<RoomStateChange>(RoomStateChange.AccessChanged(room)), h.seen)
        val event = h.event(id) as RoomEventPayload.SetAccess
        assertEquals(RMember, event.target)
        assertEquals(cause, event.cause)
    }

    @Test
    fun publishMemberInvite_commitsInvitedRow_withoutPushingToTheInvitee() = runTest {
        val room = h.booted(backgroundScope, history(listOf(RAdmin)))
        runCurrent()
        h.seen.clear()
        val cause = MessageId(Uuid.random())

        val id = h.projector.publishMemberInvite(room, ROutsider, cause)

        assertEquals(RoomMemberStatus.INVITED, h.cell(room, ROutsider)?.status)
        assertTrue(h.router.sent.none { it.target == ROutsider })
        assertTrue(h.router.sent.any { it.target == RAdmin && it.payload.messageId == id })
        assertEquals(cause, (h.event(id) as RoomEventPayload.MemberInvite).cause)
        assertTrue(h.seen.none { it is RoomStateChange.MemberAdded || it is RoomStateChange.MemberRemoved })
    }

    @Test
    fun publishRelation_block_removesTheOtherAccountAndPushesOnlyToOwnDevices() = runTest {
        val room = h.booted(backgroundScope, directHistory(RMember))
        runCurrent()
        h.seen.clear()

        val id = h.projector.publishRelation(room, RelationValue.BLOCKED)

        val row = h.row(room, RMember)
        assertEquals(RoomMemberStatus.REMOVED, row.status)
        assertEquals(id, row.removalNodeId)
        assertEquals(PairRelation.NONE.copy(cause = id), h.relation(room))
        assertEquals(listOf(ROwner to id), h.router.sent.map { it.target to it.payload.messageId })
        assertTrue(h.seen.contains(RoomStateChange.MemberRemoved(room, RMember)))
        assertTrue(h.seen.contains(RoomStateChange.RelationChanged(room)))
    }

    @Test
    fun publishRelation_request_commitsTheRelationAndPushesToTheOther() = runTest {
        val room = h.booted(backgroundScope, directHistory(RMember))
        runCurrent()
        assertEquals(PairRelation.NONE, h.relation(room))
        h.seen.clear()

        val id = h.projector.publishRelation(room, RelationValue.FRIEND)

        assertEquals(RelationState.REQUESTED, h.relation(room).state)
        assertEquals(ROwner, h.relation(room).requester)
        assertTrue(h.router.sent.any { it.target == RMember && it.payload.messageId == id })
        assertEquals(listOf<RoomStateChange>(RoomStateChange.RelationChanged(room)), h.seen)
    }

    @Test
    fun publishMemberBan_commitsBannedRow_andPushesTheNodeToTheTarget() = runTest {
        val room = h.booted(backgroundScope, history(listOf(RMember)))
        runCurrent()
        h.seen.clear()

        val id = h.projector.publishMemberBan(room, RMember)

        val row = h.row(room, RMember)
        assertEquals(RoomMemberStatus.BANNED, row.status)
        assertEquals(id, row.removalNodeId)
        assertTrue(h.router.sent.any { it.target == RMember && it.payload.messageId == id })
        assertTrue(h.seen.contains(RoomStateChange.MemberRemoved(room, RMember)))
        assertTrue(h.seen.contains(RoomStateChange.AccessChanged(room)))
    }

    @Test
    fun publishHelpers_appendTheirEventWithTheCause() = runTest {
        val room = h.booted(backgroundScope, history(listOf(RMember)))
        runCurrent()
        val cause = MessageId(Uuid.random())

        val events = listOf(
            h.projector.publishMemberAdd(room, ROutsider, cause),
            h.projector.publishAddAdmin(room, RMember, cause),
            h.projector.publishRemoveAdmin(room, RMember, cause),
            h.projector.publishMemberRemove(room, ROutsider, null, cause),
            h.projector.publishMemberUnban(room, ROutsider, cause),
            h.projector.publishSetting(room, SettingEntry(SettingKeys.ARCHIVED, SettingKeys.ARCHIVED_TRUE), cause),
        ).map { h.event(it) }

        assertEquals(RoomEventPayload.MemberAdd(ROutsider, cause), events[0])
        assertEquals(RoomEventPayload.AddAdmin(RMember, cause), events[1])
        assertEquals(RoomEventPayload.RemoveAdmin(RMember, cause), events[2])
        assertEquals(RoomEventPayload.MemberRemove(ROutsider, null, cause), events[3])
        assertEquals(RoomEventPayload.MemberUnban(ROutsider, cause), events[4])
        assertEquals(RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, SettingKeys.ARCHIVED_TRUE, cause), events[5])
    }

    @Test
    fun publishMemberJoin_pushesTheNodeToTheCandidatesAsAnOrphan() = runTest {
        h.known(ROwner, RAdmin, RMember)
        val room = h.load(RoomWorld())
        val parents = listOf(MessageId(Uuid.random()), MessageId(Uuid.random()))

        val id = h.projector.publishMemberJoin(room, parents, setOf(RAdmin, RMember))

        val stored = h.storedRow(id)
        assertTrue(stored.isOrphaned)
        assertEquals(parents.toSet(), stored.payload.prevIds.toSet())
        assertEquals(
            setOf(RAdmin, RMember),
            h.router.sent.filter { it.payload.messageId == id }.map { it.target }.toSet(),
        )
        // The orphan has no genesis: nothing is committed.
        assertEquals(RoomType.UNKNOWN, h.stores.rooms.roomOf(room)?.type)
    }

    @Test
    fun publishMemberJoin_published_emitsTheJoinOnPublishedJoins() = runTest {
        h.known(ROwner, RAdmin, RMember)
        val room = h.load(RoomWorld())
        val parents = listOf(MessageId(Uuid.random()))
        val emitted = mutableListOf<PublishedJoin>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) { h.projector.publishedJoins.toList(emitted) }

        h.projector.publishMemberJoin(room, parents, setOf(RAdmin, RMember))

        assertEquals(listOf(PublishedJoin(room, parents, setOf(RAdmin, RMember))), emitted)
        collector.cancel()
    }

    @Test
    fun publishMemberJoin_moreCandidatesThanTheWireHolds_capsThePushAndTheEmittedJoin() = runTest {
        val room = h.load(RoomWorld())
        val candidates = (0 until MAX_WIRE_ID_LIST + 5).map { AccountId("candidate-$it") }.toSet()
        val emitted = mutableListOf<PublishedJoin>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) { h.projector.publishedJoins.toList(emitted) }

        h.projector.publishMemberJoin(room, listOf(MessageId(Uuid.random())), candidates)

        val capped = candidates.take(MAX_WIRE_ID_LIST).toSet()
        assertEquals(capped, emitted.single().candidates)
        assertEquals(capped, h.router.sent.map { it.target }.toSet())
        collector.cancel()
    }

    private fun avatar(name: String) = MediaEntry(
        MetadataBounds.AVATAR_KEY,
        MediaRef(fileIdOfName(name), "image/png", 10, null),
    )

    @Test
    fun controlRoom_commitsCatalogAndMetadataPerSubject() = runTest {
        val linked = RoomId(Uuid.random())
        h.known(ROwner, RAdmin)
        val w = history(members = listOf(RAdmin), type = RoomType.SPACE_CONTROL, name = "space")
        w.emit(
            ROwner,
            RoomEventPayload.SpaceMetadataSet(
                listOf(MetadataEntry(MetadataBounds.NAME_KEY, "Space"), MetadataEntry("topic", "t")),
                listOf(avatar("space")),
            ),
        )
        w.emit(ROwner, RoomEventPayload.SpaceRoomLink(linked, RoomType.TEXT_CHANNEL))
        w.emit(
            ROwner,
            RoomEventPayload.SpaceRoomMetadataSet(
                linked, listOf(MetadataEntry(MetadataBounds.NAME_KEY, "general")), listOf(avatar("general")),
            ),
        )
        val space = h.load(w)
        h.startIn(backgroundScope)
        runCurrent()

        val spaceId = SpaceId(space)
        assertEquals(RoomType.SPACE_CONTROL, h.stores.rooms.roomOf(space)?.type)
        assertEquals(mapOf(linked to RoomType.TEXT_CHANNEL), h.stores.spaces.catalogOf(spaceId).links)
        assertEquals(
            setOf("name", "topic"),
            h.stores.metadata.entriesOf(MetadataSubject.Space(spaceId), space).map { it.key }.toSet(),
        )
        val spaceMedia = h.stores.metadata.mediaOf(MetadataSubject.Space(spaceId), space).single()
        assertEquals(space, spaceMedia.scopeRoom)
        assertEquals(
            listOf(MetadataEntry("name", "general")),
            h.stores.metadata.entriesOf(MetadataSubject.Room(linked), space),
        )
        assertEquals(space, h.stores.metadata.mediaOf(MetadataSubject.Room(linked), space).single().scopeRoom)
        // The boot baseline is silent.
        assertEquals(
            listOf<RoomStateChange>(RoomStateChange.RoomCommitted(space, "space", RoomType.SPACE_CONTROL)),
            h.seen,
        )

        // A later metadata publish changes the space.
        h.seen.clear()
        h.projector.publishSpaceMetadata(spaceId, listOf(MetadataEntry("topic", null)), emptyList())
        assertEquals(listOf("name"), h.stores.metadata.entriesOf(MetadataSubject.Space(spaceId), space).map { it.key })
        assertTrue(h.seen.contains(RoomStateChange.SpaceChanged(spaceId)))
    }

    @Test
    fun controlRoom_commitsRolesAssignmentsAndRoleMetadata_andDropsADeletedRolesMetadata() = runTest {
        val role = RoleId(Uuid.random())
        h.known(ROwner)
        val w = history(type = RoomType.SPACE_CONTROL, name = "space")
        w.emit(ROwner, RoomEventPayload.RoleCreated(role, listOf(MetadataEntry(MetadataBounds.NAME_KEY, "Staff"))))
        w.emit(ROwner, RoomEventPayload.RoleAssign(ROwner, role))
        val space = h.load(w)
        h.startIn(backgroundScope)
        runCurrent()

        val spaceId = SpaceId(space)
        val catalog = h.stores.spaces.catalogOf(spaceId)
        assertEquals(listOf(role), catalog.roles)
        assertEquals(mapOf(ROwner to setOf(role)), catalog.assignments)
        assertEquals(
            listOf(MetadataEntry(MetadataBounds.NAME_KEY, "Staff")),
            h.stores.metadata.entriesOf(MetadataSubject.Role(role), space),
        )

        h.projector.publishRoleDeleted(spaceId, role)

        val after = h.stores.spaces.catalogOf(spaceId)
        assertEquals(emptyList(), after.roles)
        assertEquals(emptyMap(), after.assignments)
        assertEquals(emptyList(), h.stores.metadata.entriesOf(MetadataSubject.Role(role), space))
    }

    @Test
    fun publishSpaceMetadata_pushesChangedHotMediaToTheControlRoomMembers() = runTest {
        val w = history(members = listOf(RAdmin), type = RoomType.SPACE_CONTROL, name = "space")
        val space = h.booted(backgroundScope, w)
        runCurrent()
        val entry = avatar("pushed")
        // A control room ignores adds: the admin joins on an invite.
        val invite = h.projector.publishMemberInvite(space, RAdmin)
        val join = w.emit(RAdmin, RoomEventPayload.MemberJoin(), listOf(invite))
        h.deliver(space, w, join)
        runCurrent()

        h.projector.publishSpaceMetadata(SpaceId(space), emptyList(), listOf(entry))

        assertEquals(listOf(requireNotNull(entry.ref).fileId to RAdmin), h.attachments.pushes)
    }

    @Test
    fun publishSpaceCreated_createsAControlRoomWithTheAuthorAsOnlyMember() = runTest {
        h.known(ROwner)
        h.startIn(backgroundScope)
        runCurrent()

        val spaceId = h.projector.publishSpaceCreated("My space")
        runCurrent()

        assertEquals(RoomType.SPACE_CONTROL, h.stores.rooms.roomOf(spaceId.roomId)?.type)
        assertEquals(listOf(ROwner), h.stores.rooms.membersOfRoom(spaceId.roomId))
        assertTrue(RoomStateChange.SpaceChanged(spaceId) in h.seen)
    }

}
