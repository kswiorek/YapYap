package org.yapyap.orchestrator.space

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.ServiceWorld
import org.yapyap.orchestrator.dag.SpaceIds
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
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.RoomWrite
import org.yapyap.testfixtures.RoomWriteKind
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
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

private fun row(
    account: AccountId,
    status: RoomMemberStatus = RoomMemberStatus.ACTIVE,
    role: RoomMemberRole = RoomMemberRole.MEMBER,
    cause: MessageId? = null,
) = RoomMember(account, role, status, causeNodeId = cause)

/** A write of the reconciler that takes a member out of [roomId]. */
private fun remove(roomId: RoomId, target: AccountId, cause: MessageId?, successor: AccountId? = null) =
    RoomWrite(RoomWriteKind.MEMBER_REMOVE, roomId, target, cause, successor)

private fun add(roomId: RoomId, target: AccountId, cause: MessageId?) =
    RoomWrite(RoomWriteKind.MEMBER_ADD, roomId, target, cause)

private fun join(roomId: RoomId, parents: List<MessageId>, candidates: Set<AccountId>) =
    RoomWrite(RoomWriteKind.MEMBER_JOIN, roomId, detail = parents to candidates)

/** The reconciler of [local]'s device over the real stores; a join it writes leaves its node in the log. */
private class Harness(val local: AccountId) {
    val clock = FakeClock(epochSeconds(1000))
    val world = ServiceWorld(localAccount = local, localDevice = PeerId("device-of-${local.id}"))
    val spaceRepository = world.stores.spaces
    val config = MutableStateFlow(OrchestratorConfig())
    val changes = world.roomEvents.changes
    val writes = world.roomEvents.writes
    val spaceId = SpaceId(RoomId(Uuid.random()))
    val reconciler = DefaultSpaceReconciler(
        roomEventProjector = world.roomEvents,
        roomRepository = world.stores.rooms,
        spaceRepository = spaceRepository,
        offerInbox = DefaultSpaceOfferInbox(
            spaceRepository, world.stores.rooms, world.stores.identity, world.identities, config, clock,
        ),
        messageRepository = world.stores.messages,
        joins = SpaceJoins(world.stores.rooms, world.stores.messages),
        localIdentity = world.identities,
        views = SpaceViewReader(world.stores.rooms, spaceRepository, world.crypto),
        orchestratorConfig = config,
        roomChanges = changes,
        clock = clock,
    )

    init {
        world.roomEvents.afterPublish = { write ->
            if (write.kind == RoomWriteKind.MEMBER_JOIN) {
                val (parents, _) = write.detail as Pair<*, *>
                node(write.roomId, local, prevIds = (parents as List<*>).filterIsInstance<MessageId>(), id = write.id)
            }
        }
    }

    private suspend fun accounts(accounts: Iterable<AccountId>) {
        for (account in accounts) world.account(account)
    }

    /** The space: its control room rows and its catalog; [access] is the default role's bits per room. */
    suspend fun space(
        members: List<RoomMember>,
        access: Map<RoomId, Set<AccessBit>> = emptyMap(),
        formerOwners: Set<AccountId> = emptySet(),
    ) {
        accounts(listOf(OWNER, ME, ALICE, BOB))
        val role = SpaceIds.defaultRoleId(world.crypto, spaceId)
        world.commitRoom(
            spaceId.roomId,
            RoomType.SPACE_CONTROL,
            members,
            name = "space",
            settings = RoomSettings(emptySet(), JoinPolicy.CLOSED, false, null),
            catalog = SpaceCatalog(
                links = access.keys.associateWith { RoomType.TEXT_CHANNEL },
                access = access.mapKeys { (roomId, _) -> roomId to role },
                archivedRooms = emptySet(),
                formerOwners = formerOwners,
                roles = emptyList(),
                assignments = emptyMap(),
            ),
        )
    }

    suspend fun room(roomId: RoomId, members: List<RoomMember>) = world.commitRoom(
        roomId,
        RoomType.TEXT_CHANNEL,
        members,
        space = spaceId,
        settings = RoomSettings(setOf(AccessBit.WRITE), JoinPolicy.CLOSED, false, null),
    )

    /** Stores a node; a room not held yet gets the bare row its first node would give it. */
    suspend fun node(
        roomId: RoomId,
        author: AccountId,
        event: RoomEventPayload = RoomEventPayload.MemberJoin(),
        prevIds: List<MessageId> = emptyList(),
        id: MessageId = MessageId(Uuid.random()),
        orphaned: Boolean = false,
    ): MessageId {
        if (world.stores.rooms.roomOf(roomId) == null) {
            world.stores.rooms.ensureRoomExists(roomId, RoomType.TEXT_CHANNEL, "room")
        }
        return world.event(roomId, author, event, prevIds, id, orphaned).messageId
    }

    suspend fun controlHead(author: AccountId): MessageId = node(spaceId.roomId, author)

    suspend fun offer(
        inviter: AccountId,
        roomParents: Map<RoomId, List<MessageId>>,
        candidates: List<AccountId> = listOf(OWNER, local),
        controlParents: List<MessageId> = emptyList(),
    ) {
        spaceRepository.upsertOffer(
            StoredSpaceOffer(spaceId, inviter, controlParents, roomParents, candidates, null, epochSeconds(900)),
        )
    }

    suspend fun reconcile() = reconciler.reconcile(spaceId)
}

class DefaultSpaceReconcilerTest {

    private val roomId = RoomId(Uuid.random())
    private val harnesses = mutableListOf<Harness>()

    private fun harness(local: AccountId) = Harness(local).also { harnesses += it }

    @AfterTest
    fun closeWorlds() = harnesses.forEach { it.world.close() }

    @Test
    fun reconcile_adminDevice_executesCorrectionsWithTheControlHeadAsCause() = runTest {
        val h = harness(OWNER)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER)))
        val head = h.controlHead(OWNER)

        h.reconcile()

        assertEquals(listOf(add(roomId, ALICE, head)), h.writes)
    }

    @Test
    fun reconcile_roomAtDesiredState_writesNothing() = runTest {
        val h = harness(OWNER)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE)))
        h.controlHead(OWNER)

        h.reconcile()

        assertEquals(emptyList(), h.writes)
    }

    @Test
    fun reconcile_roomSettingsAhead_publishesSettingNarrowingFirst() = runTest {
        val h = harness(OWNER)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE)), mapOf(roomId to setOf(AccessBit.READ)))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER)))
        val head = h.controlHead(OWNER)

        h.reconcile()

        val narrowing = RoomSettingEntries.defaultBits(setOf(AccessBit.READ))
        assertEquals(
            listOf(
                RoomWrite(RoomWriteKind.SETTING, roomId, cause = head, detail = narrowing),
                add(roomId, ALICE, head),
            ),
            h.writes,
        )
    }

    @Test
    fun reconcile_nonAdmin_executesOnlyItsOwnJoin() = runTest {
        val h = harness(BOB)
        h.space(
            listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB), row(ALICE)),
            mapOf(roomId to READ_WRITE),
        )
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.INVITED)))
        val genesis = h.node(roomId, OWNER)
        h.controlHead(OWNER)

        h.reconcile()

        assertEquals(
            listOf(join(roomId, listOf(genesis), setOf(OWNER))),
            h.writes,
        )
    }

    @Test
    fun reconcile_nonAdminOutOfTheSpace_leavesItsRoomWithoutWaitingForTheGrace() = runTest {
        val h = harness(BOB)
        h.space(
            listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.REMOVED)),
            mapOf(roomId to READ_WRITE),
        )
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)))
        val head = h.controlHead(OWNER)

        h.reconcile()

        assertEquals(listOf(remove(roomId, BOB, head)), h.writes)
    }

    @Test
    fun reconcile_roomOwnerOutOfTheSpace_handsTheRoomOverToTheSpaceOwner() = runTest {
        val h = harness(BOB)
        h.space(
            listOf(row(ALICE, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.REMOVED)),
            mapOf(roomId to READ_WRITE),
            formerOwners = setOf(BOB),
        )
        h.room(roomId, listOf(row(BOB, role = RoomMemberRole.OWNER), row(ALICE)))
        val head = h.controlHead(ALICE)

        h.reconcile()

        assertEquals(listOf(remove(roomId, BOB, head, ALICE)), h.writes)
    }

    @Test
    fun reconcile_roomMemberCauseNotHeld_writesNothingUntilTheStaleWaitElapses() = runTest {
        val h = harness(OWNER)
        val unknownCause = MessageId(Uuid.random())
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE, cause = unknownCause)))
        val head = h.controlHead(OWNER)

        h.reconcile()
        assertEquals(emptyList(), h.writes)

        h.clock.advanceBy(h.config.value.staleCauseWait)
        h.reconcile()

        assertEquals(listOf(remove(roomId, ALICE, head)), h.writes)
    }

    @Test
    fun reconcile_roomOwnerOutOfTheSpaceWhileSpaceOwnerNotInTheRoom_handsOverAnyway() = runTest {
        val h = harness(BOB)
        h.space(
            listOf(row(ALICE, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.REMOVED)),
            mapOf(roomId to READ_WRITE),
            formerOwners = setOf(BOB),
        )
        h.room(roomId, listOf(row(BOB, role = RoomMemberRole.OWNER)))
        val head = h.controlHead(ALICE)

        h.reconcile()

        assertEquals(listOf(remove(roomId, BOB, head, ALICE)), h.writes)
    }

    @Test
    fun reconcile_roomOwnerStillInTheSpaceButNotItsOwner_handsTheRoomOver() = runTest {
        val h = harness(BOB)
        h.space(
            listOf(row(ALICE, role = RoomMemberRole.OWNER), row(BOB)),
            mapOf(roomId to READ_WRITE),
            formerOwners = setOf(BOB),
        )
        h.room(roomId, listOf(row(BOB, role = RoomMemberRole.OWNER), row(ALICE)))
        val head = h.controlHead(ALICE)

        h.reconcile()

        assertEquals(listOf(remove(roomId, BOB, head, ALICE)), h.writes)
    }

    @Test
    fun reconcile_roomOwnerWhoseSpaceOwnerIsBannedInTheRoom_writesNothing() = runTest {
        val h = harness(BOB)
        h.space(
            listOf(row(ALICE, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.REMOVED)),
            mapOf(roomId to READ_WRITE),
            formerOwners = setOf(BOB),
        )
        h.room(roomId, listOf(row(BOB, role = RoomMemberRole.OWNER), row(ALICE, RoomMemberStatus.BANNED)))
        h.controlHead(ALICE)

        h.reconcile()

        assertEquals(emptyList(), h.writes)
    }

    @Test
    fun reconcile_causeNeverArrives_correctsAfterTheWaitWithoutSyncing() = runTest {
        val h = harness(OWNER)
        val unknownCause = MessageId(Uuid.random())
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE, cause = unknownCause)))
        val head = h.controlHead(OWNER)
        val wait = h.config.value.staleCauseWait

        h.reconcile()
        h.clock.advanceBy(wait - 1.seconds)
        h.reconcile()
        assertEquals(emptyList(), h.writes)

        h.clock.advanceBy(1.seconds)
        h.reconcile()

        assertEquals(listOf(remove(roomId, ALICE, head)), h.writes)
    }

    @Test
    fun reconcile_causeHeldFromAnotherRoom_doesNotHoldTheCorrectionBack() = runTest {
        val h = harness(OWNER)
        val foreign = h.node(RoomId(Uuid.random()), ALICE)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE, cause = foreign)))
        val head = h.controlHead(OWNER)

        h.reconcile()

        assertEquals(listOf(remove(roomId, ALICE, head)), h.writes)
    }

    @Test
    fun reconcile_causeArrivesLater_writesTheCorrection() = runTest {
        val h = harness(OWNER)
        val cause = MessageId(Uuid.random())
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE, cause = cause)))
        val oldHead = h.controlHead(OWNER)
        h.reconcile()

        h.node(h.spaceId.roomId, OWNER, prevIds = listOf(oldHead), id = cause)
        val newHead = h.controlHead(OWNER)
        h.reconcile()

        assertEquals(listOf(remove(roomId, ALICE, newHead)), h.writes)
    }

    @Test
    fun reconcile_correctionAfterAnotherAccountsAction_waitsOutTheGrace() = runTest {
        val h = harness(ME)
        h.space(
            listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ME, role = RoomMemberRole.ADMIN), row(ALICE)),
            mapOf(roomId to READ_WRITE),
        )
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ME, role = RoomMemberRole.ADMIN)))
        val head = h.controlHead(OWNER)

        h.reconcile()
        assertEquals(emptyList(), h.writes)

        h.clock.advanceBy(29.seconds)
        h.reconcile()
        assertEquals(emptyList(), h.writes)

        h.clock.advanceBy(1.seconds)
        h.reconcile()
        assertEquals(listOf(add(roomId, ALICE, head)), h.writes)
    }

    @Test
    fun reconcile_correctionNoLongerPlanned_restartsItsGraceWhenItReturns() = runTest {
        val h = harness(ME)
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

        assertEquals(emptyList(), h.writes)
    }

    @Test
    fun reconcile_joinHeldRoomWithOutstandingJoin_doesNotJoinAgain() = runTest {
        val h = harness(BOB)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.INVITED)))
        val genesis = h.node(roomId, OWNER)
        h.node(roomId, BOB, RoomEventPayload.MemberJoin(), listOf(genesis))
        h.controlHead(OWNER)

        h.reconcile()

        assertEquals(emptyList(), h.writes)
    }

    @Test
    fun reconcile_orphanJoinOfAHeldRoom_isOutstandingEvenWithAForeignFrontier() = runTest {
        val h = harness(BOB)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.INVITED)))
        val genesis = h.node(roomId, OWNER)
        h.node(roomId, BOB, RoomEventPayload.MemberJoin(), listOf(MessageId(Uuid.random())), orphaned = true)
        h.node(roomId, OWNER, RoomEventPayload.MemberInvite(BOB), listOf(genesis))
        h.controlHead(OWNER)

        h.reconcile()

        assertEquals(emptyList(), h.writes)
    }

    @Test
    fun reconcile_foldedJoinIgnoredAndThenAForeignNodeArrives_joinsAgainOnTheNewFrontier() = runTest {
        val h = harness(BOB)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.INVITED)))
        val genesis = h.node(roomId, OWNER)
        val ignoredJoin = h.node(roomId, BOB, RoomEventPayload.MemberJoin(), listOf(genesis))
        h.controlHead(OWNER)
        h.reconcile()
        assertEquals(emptyList(), h.writes)

        val reopened = h.node(roomId, OWNER, RoomEventPayload.MemberInvite(BOB), listOf(ignoredJoin))
        h.reconcile()

        assertEquals(listOf(join(roomId, listOf(reopened), setOf(OWNER))), h.writes)
    }

    @Test
    fun reconcile_offeredRoomNotHeld_joinsOnTheOffersParentsPushedToTheOffersCandidates() = runTest {
        val h = harness(BOB)
        val p1 = MessageId(Uuid.random())
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)), mapOf(roomId to READ_WRITE))
        h.offer(OWNER, mapOf(roomId to listOf(p1)), candidates = listOf(OWNER, ALICE, BOB))

        h.reconcile()

        assertEquals(listOf(join(roomId, listOf(p1), setOf(OWNER, ALICE))), h.writes)
    }

    @Test
    fun reconcile_joinHeldRoomOnTheFrontier_joinsOnTheFrontierPushedToTheActiveMembers() = runTest {
        val h = harness(BOB)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE), row(BOB, RoomMemberStatus.INVITED)))
        val genesis = h.node(roomId, OWNER)
        h.controlHead(OWNER)

        h.reconcile()

        assertEquals(
            listOf(join(roomId, listOf(genesis), setOf(OWNER, ALICE))),
            h.writes,
        )
    }

    @Test
    fun reconcile_offeredRooms_joinsEachLinkedOneAndDeletesTheOffer() = runTest {
        val h = harness(BOB)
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
                join(roomId, listOf(p1), setOf(OWNER)),
                join(room2, listOf(p2), setOf(OWNER)),
            ),
            h.writes,
        )
        assertEquals(emptyList(), h.spaceRepository.offers())
    }

    @Test
    fun reconcile_offeredRoomWithLocalJoinOutstanding_isNotJoinedTwice() = runTest {
        val h = harness(BOB)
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

        assertEquals(listOf(join(room2, listOf(p2), setOf(OWNER))), h.writes)
        assertEquals(emptyList(), h.spaceRepository.offers())
    }

    @Test
    fun reconcile_offeredRoomMissingFromTheCatalog_keepsTheOfferUntilTheControlViewReachesIt() = runTest {
        val h = harness(BOB)
        val missingParent = MessageId(Uuid.random())
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)), emptyMap())
        h.offer(OWNER, mapOf(roomId to listOf(MessageId(Uuid.random()))), controlParents = listOf(missingParent))

        h.reconcile()
        assertEquals(1, h.spaceRepository.offers().size)

        h.node(h.spaceId.roomId, OWNER, id = missingParent)
        h.reconcile()

        assertEquals(emptyList(), h.writes)
        assertEquals(emptyList(), h.spaceRepository.offers())
    }

    @Test
    fun reconcile_offeredRoomWithoutParents_keepsTheOffer() = runTest {
        val h = harness(BOB)
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB)), mapOf(roomId to READ_WRITE))
        h.offer(OWNER, mapOf(roomId to emptyList()))

        h.reconcile()

        assertEquals(1, h.spaceRepository.offers().size)
    }

    @Test
    fun reconcile_offerBeforeTheControlJoin_joinsNothing() = runTest {
        val h = harness(BOB)
        h.space(
            listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.INVITED)),
            mapOf(roomId to READ_WRITE)
        )
        h.offer(OWNER, mapOf(roomId to listOf(MessageId(Uuid.random()))))

        h.reconcile()

        assertEquals(emptyList(), h.writes)
        assertEquals(1, h.spaceRepository.offers().size)
    }

    @Test
    fun reconcile_offerWithControlJoinStillOutstanding_joinsTheRooms() = runTest {
        val h = harness(BOB)
        val p1 = MessageId(Uuid.random())
        h.space(
            listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.INVITED)),
            mapOf(roomId to READ_WRITE)
        )
        h.node(h.spaceId.roomId, BOB)
        h.offer(OWNER, mapOf(roomId to listOf(p1)))

        h.reconcile()

        assertEquals(listOf(join(roomId, listOf(p1), setOf(OWNER))), h.writes)
    }

    @Test
    fun reconcile_bannedControlRow_joinsNothing() = runTest {
        val h = harness(BOB)
        h.space(
            listOf(row(OWNER, role = RoomMemberRole.OWNER), row(BOB, RoomMemberStatus.BANNED)),
            mapOf(roomId to READ_WRITE)
        )
        h.offer(OWNER, mapOf(roomId to listOf(MessageId(Uuid.random()))))

        h.reconcile()

        assertEquals(emptyList(), h.writes)
        assertEquals(1, h.spaceRepository.offers().size)
    }

    @Test
    fun reconcile_unknownSpace_doesNothing() = runTest {
        val h = harness(OWNER)

        h.reconcile()

        assertEquals(emptyList(), h.writes)
        assertNull(h.world.stores.rooms.roomOf(h.spaceId.roomId))
    }

    @Test
    fun stop_graceWakeupPending_cancelsTheWakeup() = runTest {
        val h = harness(ME)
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
        val h = harness(OWNER)
        h.reconciler.start(backgroundScope)
        runCurrent()
        h.space(listOf(row(OWNER, role = RoomMemberRole.OWNER), row(ALICE)), mapOf(roomId to READ_WRITE))
        h.room(roomId, listOf(row(OWNER, role = RoomMemberRole.OWNER)))
        val head = h.controlHead(OWNER)

        h.changes.emit(RoomStateChange.SpaceChanged(h.spaceId))
        runCurrent()
        h.reconciler.stop()

        assertEquals(listOf(add(roomId, ALICE, head)), h.writes)
    }
}
