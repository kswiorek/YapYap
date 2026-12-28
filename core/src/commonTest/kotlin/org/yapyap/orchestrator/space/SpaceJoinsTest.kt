package org.yapyap.orchestrator.space

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.ServiceWorld
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.StoredSpaceOffer
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.testfixtures.epochSeconds

class SpaceJoinsTest {

    private val local = AccountId("local")
    private val owner = AccountId("owner")
    private val other = AccountId("other")
    private val roomId = RoomId(Uuid.random())
    private val world = ServiceWorld(local)
    private val joins = SpaceJoins(world.stores.rooms, world.stores.messages)

    @AfterTest
    fun closeWorld() = world.close()

    /** The accounts, and the room as a node of it leaves it before any fold. */
    @BeforeTest
    fun seed() = runTest {
        for (account in listOf(local, owner, other)) world.account(account)
        world.stores.rooms.ensureRoomExists(roomId, RoomType.UNKNOWN, "")
    }

    private suspend fun commit(vararg members: RoomMember) =
        world.commitRoom(roomId, RoomType.TEXT_CHANNEL, members.toList(), space = SpaceId(RoomId(Uuid.random())))

    private suspend fun node(
        author: AccountId,
        event: RoomEventPayload,
        prevIds: List<MessageId> = emptyList(),
        orphaned: Boolean = false,
    ): MessageId = world.event(roomId, author, event, prevIds, orphaned = orphaned).messageId

    private fun member(account: AccountId, status: RoomMemberStatus, removal: MessageId? = null) =
        RoomMember(account, RoomMemberRole.MEMBER, status, removalNodeId = removal)

    @Test
    fun status_activeRow_isJoined() = runTest {
        commit(member(local, RoomMemberStatus.ACTIVE))

        assertEquals(JoinStatus.JOINED, joins.status(roomId, local))
    }

    @Test
    fun status_bannedRow_isBanned() = runTest {
        commit(member(local, RoomMemberStatus.BANNED))

        assertEquals(JoinStatus.BANNED, joins.status(roomId, local))
    }

    @Test
    fun status_noRowAndNoJoin_isNone() = runTest {
        assertEquals(JoinStatus.NONE, joins.status(roomId, local))
    }

    @Test
    fun status_orphanJoin_isOutstanding() = runTest {
        node(local, RoomEventPayload.MemberJoin(), listOf(MessageId(Uuid.random())), orphaned = true)

        assertEquals(JoinStatus.OUTSTANDING, joins.status(roomId, local))
    }

    @Test
    fun status_foldedJoinWithOnlyOwnNodesOnTheFrontier_isOutstanding() = runTest {
        commit(member(local, RoomMemberStatus.INVITED))
        val genesis = node(local, RoomEventPayload.MemberJoin())
        node(local, RoomEventPayload.MemberJoin(), listOf(genesis))

        assertEquals(JoinStatus.OUTSTANDING, joins.status(roomId, local))
    }

    @Test
    fun status_foldedJoinAndANodeFromSomeoneElseOnTheFrontier_isNone() = runTest {
        commit(member(local, RoomMemberStatus.INVITED))
        val join = node(local, RoomEventPayload.MemberJoin())
        node(owner, RoomEventPayload.MemberInvite(local), listOf(join))

        assertEquals(JoinStatus.NONE, joins.status(roomId, local))
    }

    @Test
    fun status_joinInTheAncestryOfTheRemoval_isNone() = runTest {
        val join = node(local, RoomEventPayload.MemberJoin())
        val removal = node(local, RoomEventPayload.MemberRemove(local, null, null), listOf(join))
        commit(member(local, RoomMemberStatus.REMOVED, removal))

        assertEquals(JoinStatus.NONE, joins.status(roomId, local))
    }

    @Test
    fun candidates_offerAndActiveMembers_unionWithoutTheLocalAccount() = runTest {
        commit(member(owner, RoomMemberStatus.ACTIVE), member(local, RoomMemberStatus.INVITED))
        val offer = StoredSpaceOffer(
            SpaceId(roomId), other, emptyList(), emptyMap(), listOf(other, local), null, epochSeconds(1),
        )

        assertEquals(setOf(other, owner), joins.candidates(offer, roomId, local))
    }

    @Test
    fun candidates_noOffer_isTheActiveMembersWithoutTheLocalAccount() = runTest {
        commit(member(owner, RoomMemberStatus.ACTIVE), member(local, RoomMemberStatus.ACTIVE))

        assertEquals(setOf(owner), joins.candidates(null, roomId, local))
    }
}
