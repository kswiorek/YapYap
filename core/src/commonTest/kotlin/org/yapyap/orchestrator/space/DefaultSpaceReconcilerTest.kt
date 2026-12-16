package org.yapyap.orchestrator.space

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.SpaceIds
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.orchestrator.store.SpaceCatalog
import org.yapyap.orchestrator.store.StoredSpaceOffer
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingEntry
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSpaceRepository
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.NoopRoomEventProjector
import org.yapyap.testfixtures.RecordingSyncCoordinator
import org.yapyap.testfixtures.SyncRequest
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private val OWNER = AccountId("owner")
private val ME = AccountId("me")
private val ALICE = AccountId("alice")
private val BOB = AccountId("bob")

private val READ_WRITE = setOf(AccessBit.READ, AccessBit.WRITE)

private class FakeLocalIdentity(private val account: AccountId) : LocalIdentity {
    override suspend fun getLocalDeviceIdentity(): DeviceIdentity = error("not used")
    override suspend fun getLocalAccountIdentity(): AccountIdentity = error("not used")
    override suspend fun getLocalDeviceId(): PeerId = PeerId("device-of-${account.id}")
    override suspend fun getLocalAccountId(): AccountId = account
}

/** One publish call the reconciler made: [detail] holds what the kind adds (successor, setting, parents and candidates). */
private data class Published(
    val kind: String,
    val roomId: RoomId,
    val target: AccountId? = null,
    val cause: MessageId? = null,
    val detail: Any? = null,
)

/** Records the publishes the reconciler uses; a join leaves its node in the message store like the real projector. */
private class RecordingRoomEventProjector(
    private val messages: FakeMessageRepository,
    private val local: AccountId,
) : NoopRoomEventProjector() {
    val calls = mutableListOf<Published>()

    private fun record(call: Published): MessageId {
        calls += call
        return MessageId(Uuid.random())
    }

    override suspend fun publishMemberAdd(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?): MessageId =
        record(Published("add", roomId, targetAccountId, cause))

    override suspend fun publishMemberRemove(
        roomId: RoomId,
        targetAccountId: AccountId,
        successorAccountId: AccountId?,
        cause: MessageId?,
    ): MessageId = record(Published("remove", roomId, targetAccountId, cause, successorAccountId))

    override suspend fun publishSetting(roomId: RoomId, setting: SettingEntry, cause: MessageId?): MessageId =
        record(Published("setting", roomId, null, cause, setting))

    override suspend fun publishMemberJoin(
        roomId: RoomId,
        parents: List<MessageId>,
        candidates: Set<AccountId>,
    ): MessageId {
        val id = record(Published("join", roomId, local, null, parents to candidates))
        messages.insert(
            DagPayload.RoomEvent(
                messageId = id,
                roomId = roomId,
                senderAccountId = local,
                authorDeviceId = PeerId("device-of-${local.id}"),
                prevIds = parents,
                createdAt = epochSeconds(5000),
                eventBytes = RoomEventPayload.MemberJoin().encode(),
            ),
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
        return id
    }
}

private suspend fun spaceOffer(h: Harness, controlParents: List<MessageId>, rooms: Map<RoomId, List<MessageId>>) {
    h.spaceRepository.upsertOffer(
        StoredSpaceOffer(h.spaceId, OWNER, controlParents, rooms, listOf(OWNER), null, epochSeconds(900)),
    )
}

private fun row(
    account: AccountId,
    status: RoomMemberStatus = RoomMemberStatus.ACTIVE,
    role: RoomMemberRole = RoomMemberRole.MEMBER,
    cause: MessageId? = null,
) = RoomMember(account, role, status, causeNodeId = cause)

private class Harness(val local: AccountId) {
    val clock = FakeClock(epochSeconds(1000))
    val roomRepository = FakeRoomRepository()
    val spaceRepository = FakeSpaceRepository()
    val messages = FakeMessageRepository()
    val sync = RecordingSyncCoordinator()
    val config = MutableStateFlow(OrchestratorConfig())
    val changes = MutableSharedFlow<RoomStateChange>()
    val projector = RecordingRoomEventProjector(messages, local)
    val crypto = DefaultCryptoProvider()
    val spaceId = SpaceId(RoomId(Uuid.random()))
    val reconciler = DefaultSpaceReconciler(
        roomEventProjector = projector,
        roomRepository = roomRepository,
        spaceRepository = spaceRepository,
        offerInbox = DefaultSpaceOfferInbox(
            spaceRepository,
            roomRepository,
            InMemoryIdentityStore(),
            FakeLocalIdentity(local),
            config,
            clock
        ),
        messageRepository = messages,
        syncCoordinator = sync,
        localIdentity = FakeLocalIdentity(local),
        views = SpaceViewReader(roomRepository, spaceRepository, crypto),
        orchestratorConfig = config,
        roomChanges = changes,
        clock = clock,
    )
    private var nodeCount = 0L

    /** The space: its control room rows and its catalog; [access] is the default role's bits per room. */
    suspend fun space(
        members: List<RoomMember>,
        access: Map<RoomId, Set<AccessBit>> = emptyMap(),
        formerOwners: Set<AccountId> = emptySet(),
    ) {
        roomRepository.commitFold(
            roomId = spaceId.roomId,
            name = "space",
            type = RoomType.SPACE_CONTROL,
            spaceId = null,
            settings = RoomSettings(emptySet(), JoinPolicy.CLOSED, false, null),
            members = members,
            boundaries = emptyMap(),
        )
        val role = SpaceIds.defaultRoleId(crypto, spaceId)
        spaceRepository.replaceCatalog(
            spaceId,
            SpaceCatalog(
                links = access.keys.associateWith { RoomType.TEXT_CHANNEL },
                access = access.mapKeys { (roomId, _) -> roomId to role },
                archivedRooms = emptySet(),
                formerOwners = formerOwners,
                roles = emptyList(),
                assignments = emptyMap(),
            ),
        )
    }

    suspend fun room(roomId: RoomId, members: List<RoomMember>) {
        roomRepository.commitFold(
            roomId = roomId,
            name = "room",
            type = RoomType.TEXT_CHANNEL,
            spaceId = spaceId,
            settings = RoomSettings(setOf(AccessBit.WRITE), JoinPolicy.CLOSED, false, null),
            members = members,
            boundaries = emptyMap(),
        )
    }

    suspend fun node(
        roomId: RoomId,
        author: AccountId,
        event: RoomEventPayload = RoomEventPayload.MemberJoin(),
        prevIds: List<MessageId> = emptyList(),
        id: MessageId = MessageId(Uuid.random()),
        orphaned: Boolean = false,
    ): MessageId {
        messages.insert(
            DagPayload.RoomEvent(
                messageId = id,
                roomId = roomId,
                senderAccountId = author,
                authorDeviceId = PeerId("device-of-${author.id}"),
                prevIds = prevIds,
                createdAt = epochSeconds(++nodeCount),
                eventBytes = event.encode(),
            ),
            isOrphaned = orphaned,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
        return id
    }

    suspend fun controlHead(author: AccountId): MessageId = node(spaceId.roomId, author)

    suspend fun offer(
        inviter: AccountId,
        roomParents: Map<RoomId, List<MessageId>>,
        candidates: List<AccountId> = listOf(OWNER, local),
    ) {
        spaceRepository.upsertOffer(
            StoredSpaceOffer(spaceId, inviter, emptyList(), roomParents, candidates, null, epochSeconds(900)),
        )
    }

    suspend fun reconcile() = reconciler.reconcile(spaceId)
}

class DefaultSpaceReconcilerTest {

    private val roomId = RoomId(Uuid.random())

    @Test
    fun reconcile_adminDevice_executesCorrectionsWithTheControlHeadAsCause() = runTest {
        val h = Harness(OWNER)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER)))
        val head = h.controlHead(OWNER)

        h.reconcile()

        assertEquals(listOf(Published("add", roomId, ALICE, head)), h.projector.calls)
    }

    @Test
    fun reconcile_roomAtDesiredState_writesNothing() = runTest {
        val h = Harness(OWNER)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE)))
        h.controlHead(OWNER)

        h.reconcile()

        assertEquals(emptyList(), h.projector.calls)
    }

    @Test
    fun reconcile_roomSettingsAhead_publishesSettingNarrowingFirst() = runTest {
        val h = Harness(OWNER)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE)), mapOf(roomId to setOf(AccessBit.READ)))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE)))
        val head = h.controlHead(OWNER)

        h.reconcile()

        val call = h.projector.calls.single()
        assertEquals("setting", call.kind)
        assertEquals(head, call.cause)
        assertEquals("defaultBits", (call.detail as SettingEntry).key)
    }

    @Test
    fun reconcile_nonAdmin_executesOnlyItsOwnJoin() = runTest {
        val h = Harness(BOB)
        h.space(
            listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB), row(ALICE)),
            mapOf(roomId to READ_WRITE),
        )
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.INVITED)))
        val genesis = h.node(roomId, OWNER)
        h.controlHead(OWNER)

        h.reconcile()

        assertEquals(
            listOf(Published("join", roomId, BOB, null, listOf(genesis) to setOf(OWNER))),
            h.projector.calls,
        )
    }

    @Test
    fun reconcile_nonAdminOutOfTheSpace_leavesItsRoomWithoutWaitingForTheGrace() = runTest {
        val h = Harness(BOB)
        h.space(
            listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.REMOVED)),
            mapOf(roomId to READ_WRITE),
        )
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)))
        val head = h.controlHead(OWNER)

        h.reconcile()

        assertEquals(listOf(Published("remove", roomId, BOB, head, null)), h.projector.calls)
    }

    @Test
    fun reconcile_roomOwnerOutOfTheSpace_handsTheRoomOverToTheSpaceOwner() = runTest {
        val h = Harness(BOB)
        h.space(
            listOf(row(ALICE, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.REMOVED)),
            mapOf(roomId to READ_WRITE),
            formerOwners = setOf(BOB),
        )
        h.room(roomId, listOf(row(BOB, role = RoomMemberRole.OWNER), row(ALICE)))
        val head = h.controlHead(ALICE)

        h.reconcile()

        assertEquals(listOf(Published("remove", roomId, BOB, head, ALICE)), h.projector.calls)
    }

    @Test
    fun reconcile_roomMemberCauseNotHeld_writesNothingAndRequestsNoCauseSync() = runTest {
        val h = Harness(OWNER)
        val unknownCause = MessageId(Uuid.random())
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE, cause = unknownCause)))
        h.controlHead(OWNER)

        h.reconcile()

        assertEquals(emptyList(), h.projector.calls)
        assertEquals(emptyList(), h.sync.requests, "a cited cause is an unauthenticated claim: it mints no sync")
    }

    @Test
    fun reconcile_roomOwnerOutOfTheSpaceWhileSpaceOwnerNotInTheRoom_handsOverAnyway() = runTest {
        val h = Harness(BOB)
        h.space(
            listOf(row(ALICE, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.REMOVED)),
            mapOf(roomId to READ_WRITE),
            formerOwners = setOf(BOB),
        )
        h.room(roomId, listOf(row(BOB, role = RoomMemberRole.OWNER)))
        val head = h.controlHead(ALICE)

        h.reconcile()

        assertEquals(listOf(Published("remove", roomId, BOB, head, ALICE)), h.projector.calls)
    }

    @Test
    fun reconcile_roomOwnerStillInTheSpaceButNotItsOwner_handsTheRoomOver() = runTest {
        val h = Harness(BOB)
        h.space(
            listOf(row(ALICE, role = RoomMemberRole.OWNER), row(BOB)),
            mapOf(roomId to READ_WRITE),
            formerOwners = setOf(BOB),
        )
        h.room(roomId, listOf(row(BOB, role = RoomMemberRole.OWNER), row(ALICE)))
        val head = h.controlHead(ALICE)

        h.reconcile()

        assertEquals(listOf(Published("remove", roomId, BOB, head, ALICE)), h.projector.calls)
    }

    @Test
    fun reconcile_roomOwnerWhoseSpaceOwnerIsBannedInTheRoom_writesNothing() = runTest {
        val h = Harness(BOB)
        h.space(
            listOf(row(ALICE, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.REMOVED)),
            mapOf(roomId to READ_WRITE),
            formerOwners = setOf(BOB),
        )
        h.room(roomId, listOf(row(BOB, role = RoomMemberRole.OWNER), row(ALICE, RoomMemberStatus.BANNED)))
        h.controlHead(ALICE)

        h.reconcile()

        assertEquals(emptyList(), h.projector.calls)
    }

    @Test
    fun reconcile_causeNeverArrives_correctsAfterTheWaitWithoutSyncing() = runTest {
        val h = Harness(OWNER)
        val unknownCause = MessageId(Uuid.random())
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE, cause = unknownCause)))
        val head = h.controlHead(OWNER)
        val wait = h.config.value.staleCauseWait

        h.reconcile()
        h.clock.advanceBy(wait - 1.seconds)
        h.reconcile()
        assertEquals(emptyList(), h.projector.calls)

        h.clock.advanceBy(1.seconds)
        h.reconcile()

        assertEquals(listOf(Published("remove", roomId, ALICE, head, null)), h.projector.calls)
        assertEquals(emptyList(), h.sync.requests)
    }

    @Test
    fun reconcile_causeHeldFromAnotherRoom_doesNotHoldTheCorrectionBack() = runTest {
        val h = Harness(OWNER)
        val foreign = h.node(RoomId(Uuid.random()), ALICE)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE, cause = foreign)))
        val head = h.controlHead(OWNER)

        h.reconcile()

        assertEquals(listOf(Published("remove", roomId, ALICE, head, null)), h.projector.calls)
        assertEquals(emptyList(), h.sync.requests)
    }

    @Test
    fun reconcile_causeArrivesLater_writesTheCorrection() = runTest {
        val h = Harness(OWNER)
        val cause = MessageId(Uuid.random())
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE, cause = cause)))
        val oldHead = h.controlHead(OWNER)
        h.reconcile()

        h.node(h.spaceId.roomId, OWNER, prevIds = listOf(oldHead), id = cause)
        val newHead = h.controlHead(OWNER)
        h.reconcile()

        assertEquals(listOf(Published("remove", roomId, ALICE, newHead, null)), h.projector.calls)
    }

    @Test
    fun reconcile_correctionAfterAnotherAccountsAction_waitsOutTheGrace() = runTest {
        val h = Harness(ME)
        h.space(
            listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ME, role = RoomMemberRole.ADMIN), row(ALICE)),
            mapOf(roomId to READ_WRITE),
        )
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ME, role = RoomMemberRole.ADMIN)))
        val head = h.controlHead(OWNER)

        h.reconcile()
        assertEquals(emptyList(), h.projector.calls)

        h.clock.advanceBy(29.seconds)
        h.reconcile()
        assertEquals(emptyList(), h.projector.calls)

        h.clock.advanceBy(1.seconds)
        h.reconcile()
        assertEquals(listOf(Published("add", roomId, ALICE, head)), h.projector.calls)
    }

    @Test
    fun reconcile_correctionNoLongerPlanned_restartsItsGraceWhenItReturns() = runTest {
        val h = Harness(ME)
        val members = listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ME, role = RoomMemberRole.ADMIN))
        h.space(members + row(ALICE), mapOf(roomId to READ_WRITE))
        h.room(roomId, members)
        h.controlHead(OWNER)
        h.reconcile()
        h.clock.advanceBy(20.seconds)
        h.space(members, mapOf(roomId to READ_WRITE))
        h.reconcile()

        h.clock.advanceBy(20.seconds)
        h.space(members + row(ALICE), mapOf(roomId to READ_WRITE))
        h.reconcile()

        assertEquals(emptyList(), h.projector.calls)
    }

    @Test
    fun reconcile_joinHeldRoomWithOutstandingJoin_doesNotJoinAgain() = runTest {
        val h = Harness(BOB)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.INVITED)))
        val genesis = h.node(roomId, OWNER)
        h.node(roomId, BOB, RoomEventPayload.MemberJoin(), listOf(genesis))
        h.controlHead(OWNER)

        h.reconcile()

        assertEquals(emptyList(), h.projector.calls)
    }

    @Test
    fun reconcile_orphanJoinOfAHeldRoom_isOutstandingEvenWithAForeignFrontier() = runTest {
        val h = Harness(BOB)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.INVITED)))
        val genesis = h.node(roomId, OWNER)
        h.node(roomId, BOB, RoomEventPayload.MemberJoin(), listOf(MessageId(Uuid.random())), orphaned = true)
        h.node(roomId, OWNER, RoomEventPayload.MemberInvite(BOB), listOf(genesis))
        h.controlHead(OWNER)

        h.reconcile()

        assertEquals(emptyList(), h.projector.calls)
    }

    @Test
    fun reconcile_foldedJoinIgnoredAndThenAForeignNodeArrives_joinsAgainOnTheNewFrontier() = runTest {
        val h = Harness(BOB)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.INVITED)))
        val genesis = h.node(roomId, OWNER)
        val ignoredJoin = h.node(roomId, BOB, RoomEventPayload.MemberJoin(), listOf(genesis))
        h.controlHead(OWNER)
        h.reconcile()
        assertEquals(emptyList(), h.projector.calls)

        val reopened = h.node(roomId, OWNER, RoomEventPayload.MemberInvite(BOB), listOf(ignoredJoin))
        h.reconcile()

        assertEquals(listOf(Published("join", roomId, BOB, null, listOf(reopened) to setOf(OWNER))), h.projector.calls)
    }

    @Test
    fun reconcile_offeredRoomNotHeld_asksTheOffersCandidatesForTheMissingParentsAfterTheNormalGrace() = runTest {
        val h = Harness(BOB)
        val p1 = MessageId(Uuid.random())
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)), mapOf(roomId to READ_WRITE))
        h.offer(OWNER, mapOf(roomId to listOf(p1)), candidates = listOf(OWNER, ALICE, BOB))

        h.reconcile()

        assertEquals(
            listOf(SyncRequest(roomId, listOf(p1), null, setOf(OWNER, ALICE))),
            h.sync.requests,
        )
    }

    @Test
    fun reconcile_joinHeldRoomOnTheFrontier_asksTheOfferlessJoinsParentsOfTheActiveMembers() = runTest {
        val h = Harness(BOB)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE), row(BOB, RoomMemberStatus.INVITED)))
        val genesis = h.node(roomId, OWNER)
        h.controlHead(OWNER)

        h.reconcile()

        assertEquals(listOf(SyncRequest(roomId, listOf(genesis), null, setOf(OWNER, ALICE))), h.sync.requests)
    }

    @Test
    fun reconcile_offeredRooms_joinsEachLinkedOneAndDeletesTheOffer() = runTest {
        val h = Harness(BOB)
        val room2 = RoomId(Uuid.random())
        val unlinked = RoomId(Uuid.random())
        val p1 = MessageId(Uuid.random())
        val p2 = MessageId(Uuid.random())
        h.space(
            listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)),
            mapOf(roomId to READ_WRITE, room2 to READ_WRITE),
        )
        h.offer(OWNER, mapOf(roomId to listOf(p1), room2 to listOf(p2), unlinked to listOf(MessageId(Uuid.random()))))

        h.reconcile()

        assertEquals(
            listOf(
                Published("join", roomId, BOB, null, listOf(p1) to setOf(OWNER)),
                Published("join", room2, BOB, null, listOf(p2) to setOf(OWNER)),
            ),
            h.projector.calls,
        )
        assertEquals(emptyList(), h.spaceRepository.offers())
    }

    @Test
    fun reconcile_offeredRoomWithLocalJoinOutstanding_isNotJoinedTwice() = runTest {
        val h = Harness(BOB)
        val room2 = RoomId(Uuid.random())
        val p1 = MessageId(Uuid.random())
        val p2 = MessageId(Uuid.random())
        h.space(
            listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)),
            mapOf(roomId to READ_WRITE, room2 to READ_WRITE),
        )
        h.node(roomId, BOB, RoomEventPayload.MemberJoin(), listOf(p1))
        h.offer(OWNER, mapOf(roomId to listOf(p1), room2 to listOf(p2)))

        h.reconcile()

        assertEquals(listOf(Published("join", room2, BOB, null, listOf(p2) to setOf(OWNER))), h.projector.calls)
        assertEquals(emptyList(), h.spaceRepository.offers())
    }

    @Test
    fun reconcile_offeredRoomMissingFromTheCatalog_keepsTheOfferUntilTheControlViewReachesIt() = runTest {
        val h = Harness(BOB)
        val missingParent = MessageId(Uuid.random())
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)), emptyMap())
        spaceOffer(h, controlParents = listOf(missingParent), rooms = mapOf(roomId to listOf(MessageId(Uuid.random()))))

        h.reconcile()
        assertEquals(1, h.spaceRepository.offers().size)

        h.node(h.spaceId.roomId, OWNER, id = missingParent)
        h.reconcile()

        assertEquals(emptyList(), h.projector.calls)
        assertEquals(emptyList(), h.spaceRepository.offers())
    }

    @Test
    fun reconcile_offeredRoomWithoutParents_keepsTheOffer() = runTest {
        val h = Harness(BOB)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)), mapOf(roomId to READ_WRITE))
        spaceOffer(h, controlParents = emptyList(), rooms = mapOf(roomId to emptyList()))

        h.reconcile()

        assertEquals(1, h.spaceRepository.offers().size)
    }

    @Test
    fun reconcile_offerBeforeTheControlJoin_joinsNothing() = runTest {
        val h = Harness(BOB)
        h.space(
            listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.INVITED)),
            mapOf(roomId to READ_WRITE)
        )
        h.offer(OWNER, mapOf(roomId to listOf(MessageId(Uuid.random()))))

        h.reconcile()

        assertEquals(emptyList(), h.projector.calls)
        assertEquals(1, h.spaceRepository.offers().size)
    }

    @Test
    fun reconcile_offerWithControlJoinStillOutstanding_joinsTheRooms() = runTest {
        val h = Harness(BOB)
        val p1 = MessageId(Uuid.random())
        h.space(
            listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.INVITED)),
            mapOf(roomId to READ_WRITE)
        )
        h.node(h.spaceId.roomId, BOB)
        h.offer(OWNER, mapOf(roomId to listOf(p1)))

        h.reconcile()

        assertEquals(listOf(Published("join", roomId, BOB, null, listOf(p1) to setOf(OWNER))), h.projector.calls)
    }

    @Test
    fun reconcile_bannedControlRow_joinsNothing() = runTest {
        val h = Harness(BOB)
        h.space(
            listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.BANNED)),
            mapOf(roomId to READ_WRITE)
        )
        h.offer(OWNER, mapOf(roomId to listOf(MessageId(Uuid.random()))))

        h.reconcile()

        assertEquals(emptyList(), h.projector.calls)
        assertEquals(1, h.spaceRepository.offers().size)
    }

    @Test
    fun reconcile_unknownSpace_doesNothing() = runTest {
        val h = Harness(OWNER)

        h.reconcile()

        assertEquals(emptyList(), h.projector.calls)
        assertNull(h.roomRepository.roomOf(h.spaceId.roomId))
    }

    @Test
    fun stop_graceWakeupPending_cancelsTheWakeup() = runTest {
        val h = Harness(ME)
        h.space(
            listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ME, role = RoomMemberRole.ADMIN), row(ALICE)),
            mapOf(roomId to READ_WRITE),
        )
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ME, role = RoomMemberRole.ADMIN)))
        h.controlHead(OWNER)
        h.reconciler.start(backgroundScope)
        h.reconcile()

        h.reconciler.stop()

        assertEquals(0, backgroundScope.coroutineContext[Job]!!.children.count { it.isActive })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun start_spaceChangedOnTheFlow_runsAPassForThatSpace() = runTest {
        val h = Harness(OWNER)
        h.reconciler.start(backgroundScope)
        runCurrent()
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER)))
        val head = h.controlHead(OWNER)

        h.changes.emit(RoomStateChange.SpaceChanged(h.spaceId))
        runCurrent()
        h.reconciler.stop()

        assertEquals(listOf(Published("add", roomId, ALICE, head)), h.projector.calls)
    }
}
