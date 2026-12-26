package org.yapyap.gui.screens.shell

import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.RoomPlacement
import org.yapyap.gui.state.SpaceListItem
import org.yapyap.gui.state.SpaceMetadataKeys
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceMemberView
import org.yapyap.orchestrator.runtime.space.SpaceRoleView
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
        space: SpaceId? = null,
        hidden: Boolean = false,
        muted: Boolean = false,
        unread: Boolean = false,
        mention: Boolean = false
    ) =
        RoomListItem(
            details = RoomDetails(
                id,
                "r",
                type,
                space,
                archived = false,
                members = emptyList(),
                accessBits = setOf(AccessBit.READ),
                hasNewerContent = false,
                directAccount = null,
                ownContent = false,
                othersContent = false,
                ownStart = false,
            ),
            preview = null,
            pinned = false,
            muted = muted,
            hidden = hidden,
            unread = unread,
            mentions = if (mention) 1 else 0,
            title = "r",
            placement = RoomPlacement.MAIN,
        )

    private fun spaceRoom(
        space: SpaceId,
        id: RoomId,
        type: RoomType = RoomType.TEXT_CHANNEL,
        hidden: Boolean = false,
        muted: Boolean = false,
        unread: Boolean = false,
        mention: Boolean = false,
    ) = listItem(id, type, space, hidden, muted, unread, mention)

    private fun space(id: SpaceId, vararg rooms: RoomListItem) = SpaceListItem(
        SpaceDetails(
            id,
            "Club",
            false,
            JoinPolicy.OPEN,
            RoomMemberRole.MEMBER,
            RoleId(Uuid.random()),
            emptyList(),
            emptyMap(),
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
    fun visibleSpaceRooms_hiddenNotRevealed_listsTheTreeWithoutHidden() {
        assertEquals(listOf(voice, text), visibleSpaceRooms(club, revealed = false).map { it.details.roomId })
    }

    @Test
    fun visibleSpaceRooms_revealed_includesHiddenInPaneOrder() {
        assertEquals(
            listOf(voice, hiddenText, text),
            visibleSpaceRooms(club, revealed = true).map { it.details.roomId })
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

        assertEquals(listOf(voice, text), navigableRooms(open, listOf(club), emptyList(), emptySet()))
        assertEquals(listOf(voice, hiddenText, text), navigableRooms(open, listOf(club), emptyList(), setOf(clubId)))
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

    private fun spaceRole(name: String, hoisted: Boolean) = SpaceRoleView(
        RoleId(Uuid.random()),
        buildMap {
            put(SpaceMetadataKeys.NAME, name)
            if (hoisted) put(SpaceMetadataKeys.HOIST, "true")
        },
        emptyMap(),
    )

    private fun active(id: AccountId, role: RoomMemberRole = RoomMemberRole.MEMBER, roles: Set<RoleId> = emptySet()) =
        SpaceMemberView(id, role, RoomMemberStatus.ACTIVE, roles)

    @Test
    fun spaceMemberGroups_noRoles_isOneGroupOfActiveMembersSortedByName() {
        val owner = AccountId("o")
        val b = AccountId("b")
        val a = AccountId("a")
        val members = listOf(
            active(b),
            active(owner, RoomMemberRole.OWNER),
            active(a, RoomMemberRole.ADMIN),
            SpaceMemberView(AccountId("g"), RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, emptySet()),
        )

        val groups = spaceMemberGroups(members, mapOf(owner to "Zed", a to "Ann", b to "Bob"), emptyList())

        assertEquals(1, groups.size)
        assertNull(groups.single().role)
        assertEquals(listOf(a, b, owner), groups.single().members.map { it.accountId })
    }

    @Test
    fun spaceMemberGroups_hoistedRoles_groupInRoleOrderUnderTheHighestHeld() {
        val mods = spaceRole("Mods", hoisted = true)
        val vips = spaceRole("VIPs", hoisted = true)
        val plain = spaceRole("Plain", hoisted = false)
        val both = AccountId("both")
        val vipOnly = AccountId("vip")
        val plainOnly = AccountId("plain")
        val nobody = AccountId("nobody")
        val members = listOf(
            active(vipOnly, roles = setOf(vips.roleId)),
            active(both, roles = setOf(vips.roleId, mods.roleId)),
            active(plainOnly, roles = setOf(plain.roleId)),
            active(nobody),
        )

        val groups = spaceMemberGroups(members, emptyMap(), listOf(mods, plain, vips))

        assertEquals(listOf(mods.roleId, vips.roleId, null), groups.map { it.role?.roleId })
        assertEquals(listOf(both), groups[0].members.map { it.accountId })
        assertEquals(listOf(vipOnly), groups[1].members.map { it.accountId })
        assertEquals(setOf(plainOnly, nobody), groups[2].members.map { it.accountId }.toSet())
    }

    @Test
    fun spaceMemberGroups_hoistedRoleWithoutActiveHolders_isOmitted() {
        val mods = spaceRole("Mods", hoisted = true)
        val banned = SpaceMemberView(AccountId("x"), RoomMemberRole.MEMBER, RoomMemberStatus.BANNED, setOf(mods.roleId))

        val groups = spaceMemberGroups(listOf(banned, active(AccountId("y"))), emptyMap(), listOf(mods))

        assertEquals(listOf<RoleId?>(null), groups.map { it.role?.roleId })
    }
}
