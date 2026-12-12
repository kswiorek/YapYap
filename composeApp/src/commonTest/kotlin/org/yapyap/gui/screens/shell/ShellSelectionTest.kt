package org.yapyap.gui.screens.shell

import org.yapyap.gui.state.RoomAccess
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.SpaceListItem
import org.yapyap.gui.state.SpaceRoomItem
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceMemberView
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.uuid.Uuid

class ShellSelectionTest {
    private fun roomId() = RoomId(Uuid.random())

    private fun listItem(
        id: RoomId,
        type: RoomType = RoomType.TEXT_CHANNEL,
        muted: Boolean = false,
        unread: Boolean = false,
        mention: Boolean = false
    ) =
        RoomListItem(
            details = RoomDetails(
                id,
                "r",
                type,
                emptyList(),
                accessBits = setOf(AccessBit.READ),
                hasNewerContent = false
            ),
            preview = null,
            pinned = false,
            muted = muted,
            unread = unread,
            mentionDot = mention,
            title = "r",
        )

    private fun spaceRoom(
        space: SpaceId,
        id: RoomId,
        type: RoomType = RoomType.TEXT_CHANNEL,
        hidden: Boolean = false,
        muted: Boolean = false,
        unread: Boolean = false,
        mention: Boolean = false,
    ) = SpaceRoomItem(
        space,
        listItem(id, type, muted, unread, mention),
        RoomAccess(canWrite = true, canReact = true, canPin = true, archived = false),
        hidden
    )

    private fun space(id: SpaceId, vararg rooms: SpaceRoomItem) = SpaceListItem(
        SpaceDetails(
            id,
            "Club",
            false,
            JoinPolicy.OPEN,
            RoomMemberRole.MEMBER,
            RoleId(Uuid.random()),
            emptyMap(),
            emptyList(),
            emptyList()
        ),
        rooms.toList(),
    )

    private val clubId = SpaceId(roomId())
    private val voice = roomId()
    private val text = roomId()
    private val hiddenText = roomId()
    private val club = space(
        clubId,
        spaceRoom(clubId, voice, RoomType.VOICE_CHANNEL),
        spaceRoom(clubId, hiddenText, hidden = true),
        spaceRoom(clubId, text),
    )

    @Test
    fun destinationOf_roomOfASpace_isThatSpace() {
        assertEquals(RailDestination.Space(clubId), destinationOf(listOf(club), text))
    }

    @Test
    fun destinationOf_unknownRoom_isHome() {
        assertEquals(RailDestination.Home, destinationOf(listOf(club), roomId()))
    }

    @Test
    fun visibleSpaceRooms_hiddenNotRevealed_listsTextBeforeVoiceWithoutHidden() {
        assertEquals(listOf(text, voice), visibleSpaceRooms(club, revealed = false).map { it.item.details.roomId })
    }

    @Test
    fun visibleSpaceRooms_revealed_includesHiddenInPaneOrder() {
        assertEquals(
            listOf(hiddenText, text, voice),
            visibleSpaceRooms(club, revealed = true).map { it.item.details.roomId })
    }

    @Test
    fun roomToOpen_spaceWithRememberedRoom_opensIt() {
        assertEquals(voice, roomToOpen(RailDestination.Space(clubId), listOf(club), emptyList(), voice))
    }

    @Test
    fun roomToOpen_spaceWithGoneRememberedRoom_opensFirstVisibleTextRoom() {
        assertEquals(text, roomToOpen(RailDestination.Space(clubId), listOf(club), emptyList(), roomId()))
    }

    @Test
    fun roomToOpen_spaceWithOnlyVoiceRooms_opensNothing() {
        val voiceOnly = space(clubId, spaceRoom(clubId, voice, RoomType.VOICE_CHANNEL))

        assertNull(roomToOpen(RailDestination.Space(clubId), listOf(voiceOnly), emptyList(), null))
    }

    @Test
    fun roomToOpen_homeWithRememberedStandaloneRoom_opensIt() {
        val standalone = roomId()

        assertEquals(
            standalone,
            roomToOpen(RailDestination.Home, listOf(club), listOf(listItem(standalone)), standalone)
        )
        assertNull(roomToOpen(RailDestination.Home, listOf(club), emptyList(), standalone))
    }

    @Test
    fun navigableRooms_space_followsThePaneAndHonoursReveal() {
        val open = RailDestination.Space(clubId)

        assertEquals(listOf(text, voice), navigableRooms(open, listOf(club), emptyList(), emptySet()))
        assertEquals(listOf(hiddenText, text, voice), navigableRooms(open, listOf(club), emptyList(), setOf(clubId)))
    }

    @Test
    fun navigableRooms_home_isTheStandaloneRooms() {
        val standalone = roomId()

        assertEquals(
            listOf(standalone),
            navigableRooms(RailDestination.Home, listOf(club), listOf(listItem(standalone)), emptySet())
        )
    }

    @Test
    fun railBadge_mutedAndHiddenRooms_neverRaiseIt() {
        val quiet = space(
            clubId,
            spaceRoom(clubId, text, muted = true, unread = true, mention = true),
            spaceRoom(clubId, hiddenText, hidden = true, unread = true, mention = true),
        )

        assertEquals(RailBadge(unread = false, mentions = 0), railBadge(listOf(quiet)))
    }

    @Test
    fun railBadge_severalSpaces_sumsMentionsAndAnyUnread() {
        val other = SpaceId(roomId())
        val a = space(clubId, spaceRoom(clubId, text, mention = true, unread = true))
        val b = space(other, spaceRoom(other, roomId(), mention = true))

        assertEquals(RailBadge(unread = true, mentions = 2), railBadge(listOf(a, b)))
    }

    @Test
    fun spaceMemberGroups_activeOnly_groupsByRoleSortedByName() {
        val owner = AccountId("o")
        val b = AccountId("b")
        val a = AccountId("a")
        val gone = AccountId("g")
        val members = listOf(
            SpaceMemberView(b, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            SpaceMemberView(owner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            SpaceMemberView(a, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            SpaceMemberView(gone, RoomMemberRole.ADMIN, RoomMemberStatus.REMOVED),
        )

        val groups = spaceMemberGroups(members, mapOf(owner to "Zed", a to "Ann", b to "Bob"))

        assertEquals(listOf(RoomMemberRole.OWNER, RoomMemberRole.MEMBER), groups.map { it.role })
        assertEquals(listOf(a, b), groups.last().members.map { it.accountId })
    }
}
