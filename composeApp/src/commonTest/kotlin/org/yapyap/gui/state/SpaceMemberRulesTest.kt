package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceMemberView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.SpaceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class SpaceMemberRulesTest {
    private val local = AccountId("local")
    private val other = AccountId("other")

    private fun member(
        id: AccountId = other,
        role: RoomMemberRole = RoomMemberRole.MEMBER,
        status: RoomMemberStatus = RoomMemberStatus.ACTIVE,
    ) = SpaceMemberView(id, role, status, emptySet())

    private fun permissions(localRole: RoomMemberRole, target: SpaceMemberView) =
        SpaceMemberRules.permissions(local, localRole, target)

    @Test
    fun permissions_ownerOnMember_kickBanAndMakeAdmin() {
        val result = permissions(RoomMemberRole.OWNER, member(role = RoomMemberRole.MEMBER))

        assertEquals(MemberPermissions(kick = true, ban = true, grantAdmin = true, revokeAdmin = false), result)
    }

    @Test
    fun permissions_ownerOnAdmin_kickBanAndRemoveAdmin() {
        val result = permissions(RoomMemberRole.OWNER, member(role = RoomMemberRole.ADMIN))

        assertEquals(MemberPermissions(kick = true, ban = true, grantAdmin = false, revokeAdmin = true), result)
    }

    @Test
    fun permissions_adminOnMember_kickBanAndMakeAdmin() {
        val result = permissions(RoomMemberRole.ADMIN, member(role = RoomMemberRole.MEMBER))

        assertEquals(MemberPermissions(kick = true, ban = true, grantAdmin = true, revokeAdmin = false), result)
    }

    @Test
    fun permissions_adminOnAnotherAdmin_followsTheCoreAndAllowsIt() {
        val result = permissions(RoomMemberRole.ADMIN, member(role = RoomMemberRole.ADMIN))

        assertEquals(MemberPermissions(kick = true, ban = true, grantAdmin = false, revokeAdmin = true), result)
    }

    @Test
    fun permissions_adminOnOwner_nothing() {
        assertEquals(MemberPermissions.NONE, permissions(RoomMemberRole.ADMIN, member(role = RoomMemberRole.OWNER)))
    }

    @Test
    fun permissions_onSelf_nothing() {
        assertEquals(MemberPermissions.NONE, permissions(RoomMemberRole.OWNER, member(id = local)))
        assertEquals(
            MemberPermissions.NONE,
            permissions(RoomMemberRole.ADMIN, member(id = local, role = RoomMemberRole.ADMIN))
        )
    }

    @Test
    fun permissions_memberActing_nothing() {
        for (role in RoomMemberRole.entries) {
            assertFalse(permissions(RoomMemberRole.MEMBER, member(role = role)).any)
        }
    }

    @Test
    fun permissions_targetNotActive_nothing() {
        for (status in listOf(RoomMemberStatus.INVITED, RoomMemberStatus.BANNED, RoomMemberStatus.REMOVED)) {
            assertFalse(permissions(RoomMemberRole.OWNER, member(status = status)).any)
        }
    }

    @Test
    fun permissions_unknownLocalAccount_stillExcludesTheOwner() {
        val result = SpaceMemberRules.permissions(null, RoomMemberRole.ADMIN, member(role = RoomMemberRole.OWNER))

        assertEquals(MemberPermissions.NONE, result)
    }

    @Test
    fun canModerate_onlyOwnerAndAdmin() {
        assertTrue(SpaceMemberRules.canModerate(RoomMemberRole.OWNER))
        assertTrue(SpaceMemberRules.canModerate(RoomMemberRole.ADMIN))
        assertFalse(SpaceMemberRules.canModerate(RoomMemberRole.MEMBER))
    }

    @Test
    fun needsConfirmation_onlyKickAndBan() {
        assertEquals(
            setOf(MemberAction.KICK, MemberAction.BAN),
            MemberAction.entries.filter { it.needsConfirmation }.toSet(),
        )
    }

    private fun details(vararg members: SpaceMemberView) = SpaceDetails(
        spaceId = SpaceId(RoomId(Uuid.random())),
        name = "Club",
        archived = false,
        joinPolicy = JoinPolicy.CLOSED,
        localRole = RoomMemberRole.OWNER,
        defaultRoleId = RoleId(Uuid.random()),
        roles = emptyList(),
        metadata = emptyMap(),
        media = emptyMap(),
        members = members.toList(),
        rooms = emptyList(),
    )

    @Test
    fun successors_activeMembersExceptTheOwner() {
        val invited = AccountId("invited")
        val banned = AccountId("banned")
        val admin = AccountId("admin")
        val result = SpaceMemberRules.successors(
            details(
                member(local, RoomMemberRole.OWNER),
                member(other),
                member(admin, RoomMemberRole.ADMIN),
                member(invited, status = RoomMemberStatus.INVITED),
                member(banned, status = RoomMemberStatus.BANNED),
            ),
        )

        assertEquals(listOf(other, admin), result)
    }

    @Test
    fun successors_ownerAlone_isEmpty() {
        assertTrue(SpaceMemberRules.successors(details(member(local, RoomMemberRole.OWNER))).isEmpty())
    }
}
