package org.yapyap.orchestrator.fold.room

import org.yapyap.orchestrator.store.PairRelation
import org.yapyap.orchestrator.store.RelationState
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccessBits
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant
import kotlin.uuid.Uuid

private val Alice = AccountId("dm-alice")
private val Bob = AccountId("dm-bob")
private val Carol = AccountId("dm-carol")

private val EVERY_BIT = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN)

/** A DM world with true transitive closures: emission order is the canonical order unless a test reorders it. */
private class DirectWorld {
    val order = ArrayList<MessageId>()
    val nodes = HashMap<MessageId, RoomFoldNode>()
    private val prev = HashMap<MessageId, List<MessageId>>()
    private var clock = 0L

    fun emit(author: AccountId, event: RoomEventPayload?, parents: List<MessageId> = order.toList()): MessageId {
        val id = MessageId(Uuid.random())
        order.add(id)
        nodes[id] = RoomFoldNode(id, author, Instant.fromEpochSeconds(++clock), event, pin = false)
        prev[id] = parents
        return id
    }

    fun relation(author: AccountId, value: RelationValue, parents: List<MessageId> = order.toList()): MessageId =
        emit(author, RoomEventPayload.RelationSet(value), parents)

    fun genesis(author: AccountId = Alice, type: RoomType = RoomType.DIRECT): MessageId = emit(
        author,
        RoomEventPayload.RoomCreated(listOf(Alice, Bob).sortedBy { it.id }, "", type, null),
        emptyList(),
    )

    fun createdAt(id: MessageId): Instant = nodes.getValue(id).createdAt

    fun fold(order: List<MessageId> = this.order): RoomReplayResult {
        val memo = HashMap<MessageId, Set<MessageId>>()
        fun closure(id: MessageId): Set<MessageId> = memo.getOrPut(id) {
            prev.getValue(id).flatMapTo(HashSet()) { closure(it) + it }
        }

        val genesis =
            order.first { prev.getValue(it).isEmpty() && nodes.getValue(it).event is RoomEventPayload.RoomCreated }
        return roomFoldToFixpoint(order, nodes, order.associateWith { closure(it) }, RoomGenesisInfo(genesis))
    }
}

private fun statusOf(result: RoomReplayResult, account: AccountId): RoomMemberStatus? =
    result.output.members[account]?.status

class DirectRoomFoldTest {

    @Test
    fun genesis_directRoom_bothAccountsActiveMembersWithEveryBit() {
        val w = DirectWorld()
        val genesis = w.genesis()

        val output = w.fold().output

        assertEquals(RoomType.DIRECT, output.roomType)
        for (account in listOf(Alice, Bob)) {
            val member = output.members.getValue(account)
            assertEquals(RoomMemberRole.MEMBER, member.role)
            assertEquals(RoomMemberStatus.ACTIVE, member.status)
            assertEquals(EVERY_BIT, member.accessBits)
            assertEquals(MemberAdmission(genesis, setOf(Alice)), member.admission)
        }
        assertEquals(PairRelation.NONE, output.relation)
    }

    @Test
    fun run_directRoom_ignoresEveryEventButRelations() {
        val w = DirectWorld()
        w.genesis()
        w.emit(Alice, RoomEventPayload.MemberAdd(Carol))
        w.emit(Alice, RoomEventPayload.MemberRemove(Bob, null))
        w.emit(Bob, RoomEventPayload.MemberBan(Alice))
        w.emit(Alice, RoomEventPayload.AddAdmin(Bob))
        w.emit(Alice, RoomEventPayload.SetAccess(Bob, AccessBits.of(emptySet())))
        w.emit(Alice, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, SettingKeys.ARCHIVED_TRUE))
        w.emit(Bob, RoomEventPayload.MemberJoin())

        val output = w.fold().output

        assertEquals(setOf(Alice, Bob), output.members.keys)
        for (account in listOf(Alice, Bob)) {
            assertEquals(RoomMemberRole.MEMBER, output.members.getValue(account).role)
            assertEquals(EVERY_BIT, output.members.getValue(account).accessBits)
        }
        assertEquals(false, output.settings.archived)
    }

    @Test
    fun relationSet_outsideDirectRoom_isIgnored() {
        val w = DirectWorld()
        w.genesis(type = RoomType.TEXT_CHANNEL)
        w.relation(Alice, RelationValue.BLOCKED)

        val result = w.fold()

        assertNull(result.output.relation)
        assertEquals(RoomMemberStatus.ACTIVE, statusOf(result, Bob))
    }

    @Test
    fun relationSet_friendFromNone_isRequestByAuthor() {
        val w = DirectWorld()
        w.genesis()
        val request = w.relation(Alice, RelationValue.FRIEND)

        assertEquals(
            PairRelation(RelationState.REQUESTED, Alice, w.createdAt(request), null, request),
            w.fold().output.relation,
        )
    }

    @Test
    fun relationSet_friendAnsweringRequest_makesFriends() {
        val w = DirectWorld()
        w.genesis()
        w.relation(Alice, RelationValue.FRIEND)
        val accept = w.relation(Bob, RelationValue.FRIEND)

        assertEquals(PairRelation(RelationState.FRIENDS, null, null, null, accept), w.fold().output.relation)
    }

    @Test
    fun relationSet_requestRepeatedByRequester_keepsFirstRequest() {
        val w = DirectWorld()
        w.genesis()
        val request = w.relation(Alice, RelationValue.FRIEND)
        w.relation(Alice, RelationValue.FRIEND)

        assertEquals(request, w.fold().output.relation?.cause)
    }

    @Test
    fun relationSet_noneByRequester_withdrawsRequest() {
        val w = DirectWorld()
        w.genesis()
        w.relation(Alice, RelationValue.FRIEND)
        val withdraw = w.relation(Alice, RelationValue.NONE)

        assertEquals(PairRelation.NONE.copy(cause = withdraw), w.fold().output.relation)
    }

    @Test
    fun relationSet_noneByRequested_leavesRequest() {
        val w = DirectWorld()
        w.genesis()
        val request = w.relation(Alice, RelationValue.FRIEND)
        w.relation(Bob, RelationValue.NONE)

        assertEquals(RelationState.REQUESTED, w.fold().output.relation?.state)
        assertEquals(request, w.fold().output.relation?.cause)
    }

    @Test
    fun relationSet_declinedAnsweringRequest_rejectsWithItsTime() {
        val w = DirectWorld()
        w.genesis()
        w.relation(Alice, RelationValue.FRIEND)
        val decline = w.relation(Bob, RelationValue.DECLINED)

        assertEquals(
            PairRelation(RelationState.REJECTED, Alice, null, w.createdAt(decline), decline),
            w.fold().output.relation,
        )
    }

    @Test
    fun relationSet_declinedByRequester_isIgnored() {
        val w = DirectWorld()
        w.genesis()
        val request = w.relation(Alice, RelationValue.FRIEND)
        w.relation(Alice, RelationValue.DECLINED)

        assertEquals(request, w.fold().output.relation?.cause)
    }

    @Test
    fun relationSet_requestAfterOwnRejection_keepsRejectionTime() {
        val w = DirectWorld()
        w.genesis()
        w.relation(Alice, RelationValue.FRIEND)
        val decline = w.relation(Bob, RelationValue.DECLINED)
        val again = w.relation(Alice, RelationValue.FRIEND)

        assertEquals(
            PairRelation(RelationState.REQUESTED, Alice, w.createdAt(again), w.createdAt(decline), again),
            w.fold().output.relation,
        )
    }

    @Test
    fun relationSet_requestByRejectedAccountsPeer_startsFreshRequest() {
        val w = DirectWorld()
        w.genesis()
        w.relation(Alice, RelationValue.FRIEND)
        w.relation(Bob, RelationValue.DECLINED)
        val request = w.relation(Bob, RelationValue.FRIEND)

        assertEquals(
            PairRelation(RelationState.REQUESTED, Bob, w.createdAt(request), null, request),
            w.fold().output.relation,
        )
    }

    @Test
    fun relationSet_noneByRejectedRequester_clearsRejection() {
        val w = DirectWorld()
        w.genesis()
        w.relation(Alice, RelationValue.FRIEND)
        w.relation(Bob, RelationValue.DECLINED)
        val dismiss = w.relation(Alice, RelationValue.NONE)

        assertEquals(PairRelation.NONE.copy(cause = dismiss), w.fold().output.relation)
    }

    @Test
    fun relationSet_noneOrDeclinedWhileFriends_endsFriendship() {
        for (value in listOf(RelationValue.NONE, RelationValue.DECLINED)) {
            val w = DirectWorld()
            w.genesis()
            w.relation(Alice, RelationValue.FRIEND)
            w.relation(Bob, RelationValue.FRIEND)
            val end = w.relation(Bob, value)

            assertEquals(PairRelation.NONE.copy(cause = end), w.fold().output.relation, "$value")
        }
    }

    @Test
    fun relationSet_acceptConcurrentWithWithdraw_isVoidInEitherOrder() {
        val w = DirectWorld()
        val genesis = w.genesis()
        val request = w.relation(Alice, RelationValue.FRIEND)
        val withdraw = w.relation(Alice, RelationValue.NONE, listOf(genesis, request))
        val accept = w.relation(Bob, RelationValue.FRIEND, listOf(genesis, request))

        for (order in listOf(listOf(genesis, request, withdraw, accept), listOf(genesis, request, accept, withdraw))) {
            assertEquals(RelationState.NONE, w.fold(order).output.relation?.state, "$order")
        }
    }

    @Test
    fun relationSet_requestConcurrentWithBlock_isVoidInEitherOrder() {
        val w = DirectWorld()
        val genesis = w.genesis()
        val block = w.relation(Bob, RelationValue.BLOCKED, listOf(genesis))
        val request = w.relation(Alice, RelationValue.FRIEND, listOf(genesis))

        for (order in listOf(listOf(genesis, block, request), listOf(genesis, request, block))) {
            val result = w.fold(order)
            assertEquals(RelationState.NONE, result.output.relation?.state, "$order")
            assertEquals(RoomMemberStatus.REMOVED, statusOf(result, Alice), "$order")
        }
    }

    @Test
    fun relationSet_concurrentRequestsFromBoth_makeFriendsInEitherOrder() {
        val w = DirectWorld()
        val genesis = w.genesis()
        val fromAlice = w.relation(Alice, RelationValue.FRIEND, listOf(genesis))
        val fromBob = w.relation(Bob, RelationValue.FRIEND, listOf(genesis))

        for (order in listOf(listOf(genesis, fromAlice, fromBob), listOf(genesis, fromBob, fromAlice))) {
            assertEquals(RelationState.FRIENDS, w.fold(order).output.relation?.state, "$order")
        }
    }

    @Test
    fun relationSet_block_removesOtherAtBlockAndEndsFriendship() {
        val w = DirectWorld()
        w.genesis()
        w.relation(Alice, RelationValue.FRIEND)
        w.relation(Bob, RelationValue.FRIEND)
        val block = w.relation(Alice, RelationValue.BLOCKED)

        val output = w.fold().output

        assertEquals(PairRelation.NONE.copy(cause = block), output.relation)
        assertEquals(RoomMemberStatus.REMOVED, output.members.getValue(Bob).status)
        assertEquals(block, output.members.getValue(Bob).removalNodeId)
        assertEquals(RoomMemberStatus.ACTIVE, output.members.getValue(Alice).status)
    }

    @Test
    fun relationSet_unblock_restoresOtherWithAdmission() {
        val w = DirectWorld()
        w.genesis()
        w.relation(Alice, RelationValue.BLOCKED)
        val unblock = w.relation(Alice, RelationValue.NONE)

        val bob = w.fold().output.members.getValue(Bob)

        assertEquals(RoomMemberStatus.ACTIVE, bob.status)
        assertNull(bob.removalNodeId)
        assertEquals(MemberAdmission(unblock, setOf(Alice)), bob.admission)
    }

    @Test
    fun relationSet_unblock_leavesRelationAlone() {
        val w = DirectWorld()
        w.genesis()
        w.relation(Bob, RelationValue.FRIEND)
        val block = w.relation(Alice, RelationValue.BLOCKED)
        w.relation(Alice, RelationValue.NONE)

        assertEquals(PairRelation.NONE.copy(cause = block), w.fold().output.relation)
    }

    @Test
    fun relationSet_byBlockedAccount_isIgnored() {
        val w = DirectWorld()
        w.genesis()
        w.relation(Alice, RelationValue.BLOCKED)
        w.relation(Bob, RelationValue.FRIEND)
        w.relation(Bob, RelationValue.NONE)

        val result = w.fold()

        assertEquals(RelationState.NONE, result.output.relation?.state)
        assertEquals(RoomMemberStatus.REMOVED, statusOf(result, Bob))
    }

    @Test
    fun relationSet_requestWhileBlocking_isIgnored() {
        val w = DirectWorld()
        w.genesis()
        val block = w.relation(Alice, RelationValue.BLOCKED)
        w.relation(Alice, RelationValue.FRIEND)

        assertEquals(PairRelation.NONE.copy(cause = block), w.fold().output.relation)
    }

    @Test
    fun relationSet_unblockConcurrentWithRepeatedBlock_isVoidInEitherOrder() {
        val w = DirectWorld()
        val genesis = w.genesis()
        val block = w.relation(Alice, RelationValue.BLOCKED)
        val unblock = w.relation(Alice, RelationValue.NONE, listOf(genesis, block))
        val again = w.relation(Alice, RelationValue.BLOCKED, listOf(genesis, block))

        for (order in listOf(listOf(genesis, block, unblock, again), listOf(genesis, block, again, unblock))) {
            assertEquals(RoomMemberStatus.REMOVED, statusOf(w.fold(order), Bob), "$order")
        }
    }

    @Test
    fun relationSet_blocksByBoth_eachUnblockRestoresOnlyTheOther() {
        val w = DirectWorld()
        val genesis = w.genesis()
        w.relation(Alice, RelationValue.BLOCKED, listOf(genesis))
        w.relation(Bob, RelationValue.BLOCKED, listOf(genesis))
        w.relation(Alice, RelationValue.NONE)

        val result = w.fold()

        assertEquals(RoomMemberStatus.ACTIVE, statusOf(result, Bob))
        assertEquals(RoomMemberStatus.REMOVED, statusOf(result, Alice))
    }

    @Test
    fun fold_twoGeneses_sameMembersAndRelationInEitherOrder() {
        val w = DirectWorld()
        val fromAlice = w.genesis(Alice)
        val fromBob = w.genesis(Bob)
        val request = w.relation(Alice, RelationValue.FRIEND, listOf(fromAlice))
        val accept = w.relation(Bob, RelationValue.FRIEND, listOf(fromBob, request))

        val outputs = listOf(
            listOf(fromAlice, fromBob, request, accept),
            listOf(fromBob, fromAlice, request, accept),
        ).map { w.fold(it).output }

        for (output in outputs) {
            assertEquals(PairRelation(RelationState.FRIENDS, null, null, null, accept), output.relation)
            assertEquals(setOf(Alice, Bob), output.members.keys)
            for (member in output.members.values) {
                assertEquals(RoomMemberRole.MEMBER, member.role)
                assertEquals(RoomMemberStatus.ACTIVE, member.status)
                assertEquals(EVERY_BIT, member.accessBits)
            }
        }
    }
}
