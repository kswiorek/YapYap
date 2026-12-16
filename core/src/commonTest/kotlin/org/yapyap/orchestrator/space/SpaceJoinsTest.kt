package org.yapyap.orchestrator.space

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.orchestrator.store.StoredSpaceOffer
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

class SpaceJoinsTest {

    private val local = AccountId("local")
    private val owner = AccountId("owner")
    private val other = AccountId("other")
    private val roomId = RoomId(Uuid.random())
    private val rooms = FakeRoomRepository()
    private val messages = FakeMessageRepository()
    private val joins = SpaceJoins(rooms, messages)
    private var tick = 0L

    private suspend fun commit(vararg members: RoomMember) {
        rooms.commitFold(
            roomId = roomId,
            name = "room",
            type = RoomType.TEXT_CHANNEL,
            spaceId = SpaceId(RoomId(Uuid.random())),
            settings = RoomSettings.STANDALONE,
            members = members.toList(),
            boundaries = emptyMap(),
        )
    }

    private suspend fun node(
        author: AccountId,
        event: RoomEventPayload,
        prevIds: List<MessageId> = emptyList(),
        orphaned: Boolean = false,
    ): MessageId {
        val id = MessageId(Uuid.random())
        messages.insert(
            DagPayload.RoomEvent(
                messageId = id,
                roomId = roomId,
                senderAccountId = author,
                authorDeviceId = PeerId("device-of-${author.id}"),
                prevIds = prevIds,
                createdAt = epochSeconds(++tick),
                eventBytes = event.encode(),
            ),
            isOrphaned = orphaned,
            ancestryComplete = !orphaned,
            verificationState = VerificationState.VERIFIED,
        )
        return id
    }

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
