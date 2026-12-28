package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid
import org.yapyap.gui.state.RoomFixtures.account
import org.yapyap.gui.state.RoomFixtures.dm
import org.yapyap.gui.state.RoomFixtures.group
import org.yapyap.gui.state.RoomFixtures.item
import org.yapyap.gui.state.RoomFixtures.localDevice
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.gui.state.RoomFixtures.member
import org.yapyap.gui.state.RoomFixtures.room
import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId

class RoomPlacementTest {
    private val alice = AccountId("alice")
    private val bob = AccountId("bob")
    private val carol = AccountId("carol")

    private fun relations(friends: Set<AccountId> = emptySet(), blocked: Set<AccountId> = emptySet()) =
        Relations.EMPTY.copy(friends = friends, blocked = blocked)

    private fun placement(details: RoomDetails, relations: Relations = Relations.EMPTY) =
        placementOf(details, relations, me)

    // DM, in the order of friends.md §5.2.

    @Test
    fun placementOf_dmWithBlockedAccount_isBlockedEvenWithOwnContentOrFriendship() {
        val relations = relations(friends = setOf(alice), blocked = setOf(alice))
        assertEquals(RoomPlacement.BLOCKED, placement(dm(alice, own = true, others = true), relations))
    }

    @Test
    fun placementOf_dmWithFriend_isMainWithoutAnyContent() {
        assertEquals(RoomPlacement.MAIN, placement(dm(alice), relations(friends = setOf(alice))))
    }

    @Test
    fun placementOf_dmWithOwnContent_isMainForAStranger() {
        assertEquals(RoomPlacement.MAIN, placement(dm(alice, own = true)))
        assertEquals(RoomPlacement.MAIN, placement(dm(alice, own = true, others = true)))
    }

    @Test
    fun placementOf_dmWithOnlyTheirContent_isOthers() {
        assertEquals(RoomPlacement.OTHERS, placement(dm(alice, others = true)))
    }

    @Test
    fun placementOf_dmWithNoContent_isHidden() {
        assertEquals(RoomPlacement.HIDDEN, placement(dm(alice)))
    }

    // Group rooms.

    @Test
    fun placementOf_groupWithBlockedMember_isBlockedEvenWithOwnContent() {
        val room = group(alice, bob, own = true, start = true)
        assertEquals(RoomPlacement.BLOCKED, placement(room, relations(friends = setOf(alice), blocked = setOf(bob))))
    }

    @Test
    fun placementOf_groupWithFriend_isMain() {
        assertEquals(RoomPlacement.MAIN, placement(group(alice, bob), relations(friends = setOf(bob))))
    }

    @Test
    fun placementOf_groupWithOwnContentOrOwnStart_isMain() {
        assertEquals(RoomPlacement.MAIN, placement(group(alice, own = true)))
        assertEquals(RoomPlacement.MAIN, placement(group(alice, start = true)))
    }

    @Test
    fun placementOf_groupOfStrangersIDidNotStart_isOthersEvenWithoutContent() {
        assertEquals(RoomPlacement.OTHERS, placement(group(alice, bob)))
    }

    @Test
    fun placementOf_groupIgnoresMembersThatAreRemoved() {
        val room = group(alice, bob, removed = setOf(bob))
        assertEquals(RoomPlacement.OTHERS, placement(room, relations(blocked = setOf(bob))))
        assertEquals(RoomPlacement.OTHERS, placement(room, relations(friends = setOf(bob))))
    }

    // Unchanged cases.

    @Test
    fun placementOf_spaceRoom_isMainWhoeverIsBlocked() {
        val room = group(alice, spaceId = SpaceId(RoomId(Uuid.random())))
        assertEquals(RoomPlacement.MAIN, placement(room, relations(blocked = setOf(alice))))
    }

    @Test
    fun placementOf_roomOfAnotherKind_isMain() {
        assertEquals(RoomPlacement.MAIN, placement(group(alice, type = RoomType.UNSUPPORTED)))
    }

    @Test
    fun placementOf_localAccountNotActive_isMain() {
        val left = group(alice).let { room ->
            room.copy(members = room.members.map { if (it.accountId == me) it.copy(status = RoomMemberStatus.REMOVED) else it })
        }
        assertEquals(RoomPlacement.MAIN, placement(left))
    }

    @Test
    fun placementOf_localAccountUnknown_isMain() {
        assertEquals(RoomPlacement.MAIN, placementOf(group(alice), Relations.EMPTY, null))
    }

    // Transitions: the same room moves as its inputs change.

    @Test
    fun placementOf_befriending_movesEveryRoomWithTheFriendToMain() {
        val rooms = listOf(dm(alice, others = true), group(alice, bob))
        assertEquals(listOf(RoomPlacement.OTHERS, RoomPlacement.OTHERS), rooms.map { placement(it) })
        val friends = relations(friends = setOf(alice))
        assertEquals(listOf(RoomPlacement.MAIN, RoomPlacement.MAIN), rooms.map { placement(it, friends) })
    }

    @Test
    fun placementOf_unfriending_keepsOwnContentOnMainAndDropsTheRest() {
        val friends = relations(friends = setOf(alice))
        val theirs = dm(alice, others = true)
        val mine = group(alice, own = true)
        val strangers = group(alice, bob)
        assertEquals(listOf(RoomPlacement.MAIN, RoomPlacement.MAIN, RoomPlacement.MAIN), listOf(theirs, mine, strangers).map { placement(it, friends) })
        assertEquals(
            listOf(RoomPlacement.OTHERS, RoomPlacement.MAIN, RoomPlacement.OTHERS),
            listOf(theirs, mine, strangers).map { placement(it) },
        )
    }

    @Test
    fun placementOf_blockThenUnblock_returnsRoomsToWhereTheOtherRulesPutThem() {
        val room = dm(alice, others = true)
        val blocked = relations(blocked = setOf(alice))
        assertEquals(RoomPlacement.BLOCKED, placement(room, blocked))
        assertEquals(RoomPlacement.OTHERS, placement(room, Relations.EMPTY))
    }

    // Lists and ringing.

    @Test
    fun listedIn_standaloneRoomsOfThePlacementOnly() {
        val main = item(group(alice, own = true))
        val request = item(group(alice), RoomPlacement.OTHERS)
        val inSpace = item(group(alice, spaceId = SpaceId(RoomId(Uuid.random()))), RoomPlacement.MAIN)
        val all = listOf(main, request, inSpace)
        assertEquals(listOf(main), listedIn(all, RoomListView.MAIN))
        assertEquals(listOf(request), listedIn(all, RoomListView.REQUESTS))
        assertEquals(emptyList(), listedIn(all, RoomListView.BLOCKED))
    }

    @Test
    fun listedIn_archivedRooms_areOnlyInTheArchive_exceptBlockedOnes() {
        val main = item(group(alice, own = true), hidden = true)
        val request = item(group(alice), RoomPlacement.OTHERS, hidden = true)
        val blocked = item(dm(bob), RoomPlacement.BLOCKED, hidden = true)
        val bare = item(dm(carol), RoomPlacement.HIDDEN, hidden = true)
        val inSpace = item(group(alice, spaceId = SpaceId(RoomId(Uuid.random()))), hidden = true)
        val all = listOf(main, request, blocked, bare, inSpace)
        assertEquals(listOf(main, request), listedIn(all, RoomListView.ARCHIVED))
        assertEquals(listOf(blocked), listedIn(all, RoomListView.BLOCKED))
        assertEquals(emptyList(), listedIn(all, RoomListView.MAIN) + listedIn(all, RoomListView.REQUESTS))
    }

    @Test
    fun placementOf_selfRoom_isMain() {
        assertEquals(RoomPlacement.MAIN, placement(room(type = RoomType.SELF, members = listOf(member(me)))))
    }

    @Test
    fun ringableRooms_archivedOrHiddenRoom_doesNotRing() {
        val archived = item(group(alice, own = true), hidden = true)
        assertEquals(emptyList(), ringableRooms(listOf(archived.details.roomId), listOf(archived)))
    }

    @Test
    fun details_rings_textAndDirectOnly() {
        val ringing = RoomType.entries.filter { room(type = it).rings }
        assertEquals(listOf(RoomType.TEXT_CHANNEL, RoomType.DIRECT), ringing)
    }

    @Test
    fun ringableRooms_onlyRoomsOnMainRing() {
        val main = item(group(alice, own = true))
        val request = item(dm(bob, others = true), RoomPlacement.OTHERS)
        val blocked = item(dm(carol), RoomPlacement.BLOCKED)
        val unknown = RoomId(Uuid.random())
        val ringing = listOf(request.details.roomId, blocked.details.roomId, unknown, main.details.roomId)
        assertEquals(listOf(main.details.roomId), ringableRooms(ringing, listOf(main, request, blocked)))
    }

    @Test
    fun roomRingingHere_firstAnswered_theNextRings() {
        val first = item(group(alice, own = true))
        val second = item(dm(bob, own = true))
        val ringing = listOf(first.details.roomId, second.details.roomId)
        val items = listOf(first, second)
        val local = account(me, "Me", local = true, devices = listOf(localDevice))
        assertEquals(first.details.roomId, roomRingingHere(ringing, null, items, ringsHere = true, local = local))
        assertEquals(
            second.details.roomId,
            roomRingingHere(ringing, first.details.roomId, items, ringsHere = true, local = local),
        )
        assertEquals(null, roomRingingHere(ringing, null, items, ringsHere = false, local = local))
    }
}
