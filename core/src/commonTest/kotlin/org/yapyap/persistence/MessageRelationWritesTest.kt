package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.store.DirectRelationWrite
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** SQL contract of `selectDirectRoomEvents` (docs/modules/friends/friends.md §4.4) through `MessageRepository.relationWrites`. */
class MessageRelationWritesTest {

    private val world = ChatWorld()
    private val repository = world.messages
    private val local = world.me
    private val other = AccountId("relation-other")
    private val dm = world.addRoom(RoomType.DIRECT)
    private val otherDm = world.addRoom(RoomType.DIRECT)
    private val foreignDm = world.addRoom(RoomType.DIRECT)
    private val channel = world.addRoom()
    private var tick = 0L

    @AfterTest
    fun closeDb() = world.close()

    private suspend fun joinRooms() {
        for (room in listOf(dm, otherDm, channel)) world.join(local, room)
        world.join(other, foreignDm)
        world.join(AccountId("relation-third"), foreignDm)
    }

    private suspend fun store(
        room: RoomId,
        author: AccountId,
        event: RoomEventPayload,
        state: VerificationState = VerificationState.VERIFIED,
    ): Long {
        val at = ++tick
        world.store(world.roomEvent(author, room = room, eventBytes = event.encode(), at = at), state)
        return at
    }

    private fun relation(value: RelationValue) = RoomEventPayload.RelationSet(value)

    private fun created() = RoomEventPayload.RoomCreated(listOf(local, other), "", RoomType.DIRECT, null)

    @Test
    fun relationWrites_verifiedRelationSetsInADm_areReturnedWithAuthorValueAndTime() = runTest {
        joinRooms()
        val first = store(dm, local, relation(RelationValue.FRIEND))
        val second = store(dm, other, relation(RelationValue.DECLINED))

        assertEquals(
            setOf(
                DirectRelationWrite(dm, local, RelationValue.FRIEND, epochSeconds(first)),
                DirectRelationWrite(dm, other, RelationValue.DECLINED, epochSeconds(second)),
            ),
            repository.relationWrites(local).toSet(),
        )
    }

    @Test
    fun relationWrites_genesisAndOtherEvents_areSkipped() = runTest {
        joinRooms()
        store(dm, other, created())
        store(dm, other, RoomEventPayload.MemberJoin())

        assertEquals(emptyList(), repository.relationWrites(local))
    }

    @Test
    fun relationWrites_notVerified_areSkipped() = runTest {
        joinRooms()
        store(dm, other, relation(RelationValue.FRIEND), VerificationState.REJECTED)
        store(dm, other, relation(RelationValue.FRIEND), VerificationState.UNSUPPORTED)
        store(dm, other, relation(RelationValue.FRIEND), VerificationState.PENDING)

        assertEquals(emptyList(), repository.relationWrites(local))
    }

    @Test
    fun relationWrites_roomThatIsNotDirect_isSkipped() = runTest {
        joinRooms()
        store(channel, other, relation(RelationValue.FRIEND))

        assertEquals(emptyList(), repository.relationWrites(local))
    }

    @Test
    fun relationWrites_dmWithoutLocalMemberRow_isSkipped() = runTest {
        joinRooms()
        store(foreignDm, other, relation(RelationValue.FRIEND))

        assertEquals(emptyList(), repository.relationWrites(local))
    }

    @Test
    fun relationWrites_withRoomId_returnsThatRoomOnly() = runTest {
        joinRooms()
        val at = store(dm, other, relation(RelationValue.BLOCKED))
        store(otherDm, other, relation(RelationValue.FRIEND))

        assertEquals(
            listOf(DirectRelationWrite(dm, other, RelationValue.BLOCKED, epochSeconds(at))),
            repository.relationWrites(local, dm),
        )
        assertEquals(2, repository.relationWrites(local).size)
    }
}
