package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid
import org.yapyap.gui.state.RoomFixtures.dm
import org.yapyap.gui.state.RoomFixtures.group
import org.yapyap.gui.state.RoomFixtures.item
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.gui.state.RoomFixtures.member
import org.yapyap.gui.state.RoomFixtures.room
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId

class RoomMenuTest {
    private val alice = AccountId("alice")

    private fun options(item: RoomListItem, readOnly: Boolean = false) = roomMenuOptions(item, me, readOnly)

    @Test
    fun options_groupOnMain_offersEverything() {
        assertEquals(
            listOf(RoomMenuOption.PIN, RoomMenuOption.MUTE, RoomMenuOption.ARCHIVE, RoomMenuOption.LEAVE),
            options(item(group(alice, own = true))),
        )
    }

    @Test
    fun options_whatIsSet_canBeUndone() {
        assertEquals(
            listOf(RoomMenuOption.UNPIN, RoomMenuOption.UNMUTE, RoomMenuOption.ARCHIVE),
            options(item(dm(alice), muted = true).copy(pinned = true)),
        )
    }

    @Test
    fun options_archivedRoom_isUnarchivedButNotPinned() {
        assertEquals(
            listOf(RoomMenuOption.MUTE, RoomMenuOption.UNARCHIVE),
            options(item(dm(alice), hidden = true)),
        )
    }

    @Test
    fun options_groupTheAccountIsNoLongerIn_cannotBeLeftAgain() {
        val left = group(alice).let { it.copy(members = it.members.filter { member -> member.accountId != me }) }
        assertEquals(listOf(RoomMenuOption.PIN, RoomMenuOption.MUTE, RoomMenuOption.ARCHIVE), options(item(left)))
    }

    @Test
    fun options_requestAndBlockedRoom_areNotPinned_andTheBlockedOneNotArchived() {
        assertEquals(
            listOf(RoomMenuOption.MUTE, RoomMenuOption.ARCHIVE, RoomMenuOption.LEAVE),
            options(item(group(alice), RoomPlacement.OTHERS)),
        )
        assertEquals(listOf(RoomMenuOption.LEAVE), options(item(group(alice), RoomPlacement.BLOCKED)))
        assertEquals(emptyList(), options(item(dm(alice), RoomPlacement.BLOCKED)))
    }

    @Test
    fun options_ownRoom_isOnlyPinned() {
        val own = item(room(name = "", type = RoomType.SELF, members = listOf(member(me))))
        assertEquals(listOf(RoomMenuOption.PIN), options(own))
    }

    @Test
    fun options_spaceRoomOrReadOnlyDevice_offerNothing() {
        assertEquals(emptyList(), options(item(group(alice, spaceId = SpaceId(RoomId(Uuid.random()))))))
        assertEquals(emptyList(), options(item(group(alice)), readOnly = true))
    }

    @Test
    fun unreadArchivedCount_leavesMutedAndReadRoomsOut() {
        val rooms = listOf(item(unread = true), item(unread = true, muted = true), item())
        assertEquals(1, unreadArchivedCount(rooms))
    }
}
