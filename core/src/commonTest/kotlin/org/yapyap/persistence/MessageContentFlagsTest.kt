package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.store.RoomContentFlags
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** SQL contract of `selectRoomContentFlags` (docs/modules/friends/friends.md §5.1) through `MessageRepository.contentFlags`. */
class MessageContentFlagsTest {

    private val world = ChatWorld()
    private val repository = world.messages
    private val local = world.me
    private val other = AccountId("other-account")
    private val room = world.room
    private val otherRoom = world.addRoom()

    @AfterTest
    fun closeDb() = world.close()

    private fun text(sender: AccountId, in_: RoomId = room) = world.text(sender, room = in_)

    private suspend fun flags(): RoomContentFlags = repository.contentFlags(local)[room] ?: RoomContentFlags.NONE

    @Test
    fun contentFlags_roomWithNoMessages_isAbsent() = runTest {

        assertEquals(emptyMap(), repository.contentFlags(local))
    }

    @Test
    fun contentFlags_verifiedTextByLocal_setsOwnContentOnly() = runTest {
        world.store(text(local))

        assertEquals(RoomContentFlags(ownContent = true, othersContent = false, ownStart = false, hasUnsupported = false), flags())
    }

    @Test
    fun contentFlags_verifiedTextByOther_setsOthersContentOnly() = runTest {
        world.store(text(other))

        assertEquals(RoomContentFlags(ownContent = false, othersContent = true, ownStart = false, hasUnsupported = false), flags())
    }

    @Test
    fun contentFlags_verifiedCallByLocalAndByOther_setsBoth() = runTest {
        world.store(world.call(local))
        world.store(world.call(other))

        val result = flags()

        assertEquals(true, result.ownContent)
        assertEquals(true, result.othersContent)
    }

    @Test
    fun contentFlags_reactionAndPinOnly_countsNoContent() = runTest {
        val target = text(other)
        world.store(target)
        world.store(world.reaction(target.messageId, local))
        world.store(world.pin(target.messageId, local))

        val result = flags()

        assertEquals(false, result.ownContent)
        assertEquals(true, result.othersContent)
    }

    @Test
    fun contentFlags_reactionAndPinByOther_doNotSetOthersContent() = runTest {
        val target = text(local)
        world.store(target)
        world.store(world.reaction(target.messageId, other))
        world.store(world.pin(target.messageId, other))

        assertEquals(false, flags().othersContent)
    }

    @Test
    fun contentFlags_nonGenesisRoomEventByLocal_doesNotSetOwnStartOrContent() = runTest {
        val genesis = world.roomEvent(other, emptyList())
        world.store(genesis)
        world.store(world.roomEvent(local, listOf(genesis.messageId)))

        assertEquals(RoomContentFlags(ownContent = false, othersContent = false, ownStart = false, hasUnsupported = false), flags())
    }

    @Test
    fun contentFlags_parentlessRoomEventByLocal_setsOwnStart() = runTest {
        world.store(world.roomEvent(local, emptyList()))

        assertEquals(true, flags().ownStart)
    }

    @Test
    fun contentFlags_parentlessRoomEventByOther_doesNotSetOwnStart() = runTest {
        world.store(world.roomEvent(other, emptyList()))

        assertEquals(false, flags().ownStart)
    }

    @Test
    fun contentFlags_pendingGenesisByLocal_doesNotSetOwnStart() = runTest {
        world.store(world.roomEvent(local, emptyList()), VerificationState.PENDING)

        assertEquals(false, flags().ownStart)
    }

    @Test
    fun contentFlags_pendingAndRejectedText_countAsNoContent() = runTest {
        world.store(text(local), VerificationState.PENDING)
        world.store(text(other), VerificationState.REJECTED)

        assertEquals(RoomContentFlags.NONE, flags())
    }

    @Test
    fun contentFlags_unsupportedNode_setsHasUnsupportedWithoutContent() = runTest {
        world.store(text(other), VerificationState.UNSUPPORTED)

        assertEquals(RoomContentFlags(ownContent = false, othersContent = false, ownStart = false, hasUnsupported = true), flags())
    }

    @Test
    fun contentFlags_globalRoomMessages_areExcluded() = runTest {
        world.store(text(local, RoomId.GLOBAL))

        assertEquals(emptyMap(), repository.contentFlags(local))
    }

    @Test
    fun contentFlags_severalRooms_areFlaggedSeparately() = runTest {
        world.store(text(local))
        world.store(text(other, otherRoom))

        val all = repository.contentFlags(local)

        assertEquals(setOf(room, otherRoom), all.keys)
        assertEquals(true, all.getValue(room).ownContent)
        assertEquals(false, all.getValue(room).othersContent)
        assertEquals(false, all.getValue(otherRoom).ownContent)
        assertEquals(true, all.getValue(otherRoom).othersContent)
    }

    @Test
    fun contentFlags_roomIdGiven_returnsJustThatRoom() = runTest {
        world.store(text(local))
        world.store(text(other, otherRoom))

        assertEquals(setOf(otherRoom), repository.contentFlags(local, otherRoom).keys)
    }

    @Test
    fun contentFlags_otherLocalAccount_swapsOwnAndOthers() = runTest {
        world.store(text(local))

        val seenByOther = repository.contentFlags(other).getValue(room)

        assertEquals(false, seenByOther.ownContent)
        assertEquals(true, seenByOther.othersContent)
    }
}
