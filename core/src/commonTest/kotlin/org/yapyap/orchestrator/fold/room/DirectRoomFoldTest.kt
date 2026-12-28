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

private val Alice = AccountId("dm-alice")
private val Bob = AccountId("dm-bob")
private val Carol = AccountId("dm-carol")

private val EVERY_BIT = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN)

private val Members = listOf(Alice, Bob).sortedBy { it.id }

/** A room of the two accounts with its genesis by Alice. */
private fun dm(type: RoomType = RoomType.DIRECT): RoomWorld =
    RoomWorld().also { it.genesis(Alice, Members, roomType = type, name = "") }

private fun relation(
    w: RoomWorld,
    author: AccountId,
    value: RelationValue,
    parents: List<MessageId> = w.frontier(),
): MessageId = w.emit(author, RoomEventPayload.RelationSet(value), parents)

private fun createdAt(w: RoomWorld, id: MessageId): Instant = w.nodes.getValue(id).createdAt

private fun statusOf(result: RoomReplayResult, account: AccountId): RoomMemberStatus? =
    result.output.members[account]?.status

class DirectRoomFoldTest {

    @Test
    fun genesis_directRoom_bothAccountsActiveMembersWithEveryBit() {
        val w = dm()
        val genesis = w.genesisId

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
    fun event_withoutEffectInItsRoom_changesNothing() {
        val requested = { dm().also { relation(it, Alice, RelationValue.FRIEND) } }
        val declined = { requested().also { relation(it, Bob, RelationValue.DECLINED) } }
        val blocked = { dm().also { relation(it, Alice, RelationValue.BLOCKED) } }

        class Ignored(val name: String, val author: AccountId, val event: RoomEventPayload, val world: () -> RoomWorld)

        fun set(name: String, author: AccountId, value: RelationValue, world: () -> RoomWorld) =
            Ignored(name, author, RoomEventPayload.RelationSet(value), world)

        fun inDm(name: String, author: AccountId, event: RoomEventPayload) = Ignored(name, author, event) { dm() }

        val cases = listOf(
            inDm("member add", Alice, RoomEventPayload.MemberAdd(Carol)),
            inDm("member removal", Alice, RoomEventPayload.MemberRemove(Bob, null)),
            inDm("member ban", Bob, RoomEventPayload.MemberBan(Alice)),
            inDm("admin grant", Alice, RoomEventPayload.AddAdmin(Bob)),
            inDm("access set", Alice, RoomEventPayload.SetAccess(Bob, AccessBits.of(emptySet()))),
            inDm("archive", Alice, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, SettingKeys.ARCHIVED_TRUE)),
            inDm("join", Bob, RoomEventPayload.MemberJoin()),
            set("relation outside a DM", Alice, RelationValue.BLOCKED) { dm(RoomType.TEXT_CHANNEL) },
            set("request repeated by the requester", Alice, RelationValue.FRIEND, requested),
            set("none by the requested account", Bob, RelationValue.NONE, requested),
            set("decline by the requester", Alice, RelationValue.DECLINED, requested),
            set("none by the requester after a decline", Alice, RelationValue.NONE, declined),
            set("request by the blocked account", Bob, RelationValue.FRIEND, blocked),
            set("none by the blocked account", Bob, RelationValue.NONE, blocked),
            set("request while blocking", Alice, RelationValue.FRIEND, blocked),
        )
        for (case in cases) {
            val w = case.world()
            val before = w.fold().output
            w.emit(case.author, case.event)

            assertEquals(before, w.fold().output, case.name)
        }
    }

    @Test
    fun relationSet_friendFromNone_isRequestByAuthor() {
        val w = dm()
        val request = relation(w, Alice, RelationValue.FRIEND)

        assertEquals(
            PairRelation(RelationState.REQUESTED, Alice, createdAt(w, request), request),
            w.fold().output.relation,
        )
    }

    @Test
    fun relationSet_friendAnsweringRequest_makesFriends() {
        val w = dm()
        relation(w, Alice, RelationValue.FRIEND)
        val accept = relation(w, Bob, RelationValue.FRIEND)

        assertEquals(PairRelation(RelationState.FRIENDS, null, null, accept), w.fold().output.relation)
    }

    @Test
    fun relationSet_noneByRequester_withdrawsRequest() {
        val w = dm()
        relation(w, Alice, RelationValue.FRIEND)
        val withdraw = relation(w, Alice, RelationValue.NONE)

        assertEquals(PairRelation.NONE.copy(cause = withdraw), w.fold().output.relation)
    }

    @Test
    fun relationSet_declinedAnsweringRequest_returnsToNone() {
        val w = dm()
        relation(w, Alice, RelationValue.FRIEND)
        val decline = relation(w, Bob, RelationValue.DECLINED)

        assertEquals(PairRelation.NONE.copy(cause = decline), w.fold().output.relation)
    }

    @Test
    fun relationSet_requestAfterDecline_isFreshRequest() {
        val w = dm()
        relation(w, Alice, RelationValue.FRIEND)
        relation(w, Bob, RelationValue.DECLINED)
        val again = relation(w, Alice, RelationValue.FRIEND)

        assertEquals(
            PairRelation(RelationState.REQUESTED, Alice, createdAt(w, again), again),
            w.fold().output.relation,
        )
    }

    @Test
    fun relationSet_requestByDecliningAccount_startsFreshRequest() {
        val w = dm()
        relation(w, Alice, RelationValue.FRIEND)
        relation(w, Bob, RelationValue.DECLINED)
        val request = relation(w, Bob, RelationValue.FRIEND)

        assertEquals(
            PairRelation(RelationState.REQUESTED, Bob, createdAt(w, request), request),
            w.fold().output.relation,
        )
    }

    @Test
    fun relationSet_noneOrDeclinedWhileFriends_endsFriendship() {
        for (value in listOf(RelationValue.NONE, RelationValue.DECLINED)) {
            val w = dm()
            relation(w, Alice, RelationValue.FRIEND)
            relation(w, Bob, RelationValue.FRIEND)
            val end = relation(w, Bob, value)

            assertEquals(PairRelation.NONE.copy(cause = end), w.fold().output.relation, "$value")
        }
    }

    @Test
    fun relationSet_acceptConcurrentWithWithdraw_isVoidInEitherOrder() {
        val w = dm()
        relation(w, Alice, RelationValue.FRIEND)
        val base = w.frontier()
        val withdraw = relation(w, Alice, RelationValue.NONE, base)
        val accept = relation(w, Bob, RelationValue.FRIEND, base)

        for ((order, result) in w.foldBothOrders(withdraw, accept)) {
            assertEquals(RelationState.NONE, result.output.relation?.state, order)
        }
    }

    @Test
    fun relationSet_requestConcurrentWithBlock_isVoidInEitherOrder() {
        val w = dm()
        val base = w.frontier()
        val block = relation(w, Bob, RelationValue.BLOCKED, base)
        val request = relation(w, Alice, RelationValue.FRIEND, base)

        for ((order, result) in w.foldBothOrders(block, request)) {
            assertEquals(RelationState.NONE, result.output.relation?.state, order)
            assertEquals(RoomMemberStatus.REMOVED, statusOf(result, Alice), order)
        }
    }

    @Test
    fun relationSet_concurrentRequestsFromBoth_makeFriendsInEitherOrder() {
        val w = dm()
        val base = w.frontier()
        val fromAlice = relation(w, Alice, RelationValue.FRIEND, base)
        val fromBob = relation(w, Bob, RelationValue.FRIEND, base)

        for ((order, result) in w.foldBothOrders(fromAlice, fromBob)) {
            assertEquals(RelationState.FRIENDS, result.output.relation?.state, order)
        }
    }

    @Test
    fun relationSet_block_removesOtherAtBlockAndEndsFriendship() {
        val w = dm()
        relation(w, Alice, RelationValue.FRIEND)
        relation(w, Bob, RelationValue.FRIEND)
        val block = relation(w, Alice, RelationValue.BLOCKED)

        val output = w.fold().output

        assertEquals(PairRelation.NONE.copy(cause = block), output.relation)
        assertEquals(RoomMemberStatus.REMOVED, output.members.getValue(Bob).status)
        assertEquals(block, output.members.getValue(Bob).removalNodeId)
        assertEquals(RoomMemberStatus.ACTIVE, output.members.getValue(Alice).status)
    }

    @Test
    fun relationSet_unblock_restoresOtherWithAdmission() {
        val w = dm()
        relation(w, Alice, RelationValue.BLOCKED)
        val unblock = relation(w, Alice, RelationValue.NONE)

        val bob = w.fold().output.members.getValue(Bob)

        assertEquals(RoomMemberStatus.ACTIVE, bob.status)
        assertNull(bob.removalNodeId)
        assertEquals(MemberAdmission(unblock, setOf(Alice)), bob.admission)
    }

    @Test
    fun relationSet_unblock_leavesRelationAlone() {
        val w = dm()
        relation(w, Bob, RelationValue.FRIEND)
        val block = relation(w, Alice, RelationValue.BLOCKED)
        relation(w, Alice, RelationValue.NONE)

        assertEquals(PairRelation.NONE.copy(cause = block), w.fold().output.relation)
    }

    @Test
    fun relationSet_unblockConcurrentWithRepeatedBlock_isVoidInEitherOrder() {
        val w = dm()
        relation(w, Alice, RelationValue.BLOCKED)
        val base = w.frontier()
        val unblock = relation(w, Alice, RelationValue.NONE, base)
        val again = relation(w, Alice, RelationValue.BLOCKED, base)

        for ((order, result) in w.foldBothOrders(unblock, again)) {
            assertEquals(RoomMemberStatus.REMOVED, statusOf(result, Bob), order)
        }
    }

    @Test
    fun relationSet_blocksByBoth_eachUnblockRestoresOnlyTheOther() {
        val w = dm()
        val base = w.frontier()
        relation(w, Alice, RelationValue.BLOCKED, base)
        relation(w, Bob, RelationValue.BLOCKED, base)
        relation(w, Alice, RelationValue.NONE)

        val result = w.fold()

        assertEquals(RoomMemberStatus.ACTIVE, statusOf(result, Bob))
        assertEquals(RoomMemberStatus.REMOVED, statusOf(result, Alice))
    }

    @Test
    fun fold_twoGeneses_sameMembersAndRelationInEitherOrder() {
        val w = dm()
        val fromAlice = w.genesisId
        val fromBob = w.genesis(Bob, Members, roomType = RoomType.DIRECT, name = "")
        val request = relation(w, Alice, RelationValue.FRIEND, listOf(fromAlice))
        val accept = relation(w, Bob, RelationValue.FRIEND, listOf(fromBob, request))

        for ((order, result) in w.foldBothOrders(fromAlice, fromBob)) {
            val output = result.output
            assertEquals(PairRelation(RelationState.FRIENDS, null, null, accept), output.relation, order)
            assertEquals(setOf(Alice, Bob), output.members.keys, order)
            for (member in output.members.values) {
                assertEquals(RoomMemberRole.MEMBER, member.role, order)
                assertEquals(RoomMemberStatus.ACTIVE, member.status, order)
                assertEquals(EVERY_BIT, member.accessBits, order)
            }
        }
    }

}
