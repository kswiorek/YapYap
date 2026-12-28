package org.yapyap.gui.screens.shell

import org.yapyap.gui.state.RoomFixtures.dm
import org.yapyap.gui.state.RoomFixtures.group
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RoomMemberRulesTest {
    private val alice = AccountId("alice")

    private fun withMe(
        room: RoomDetails,
        role: RoomMemberRole,
        status: RoomMemberStatus = RoomMemberStatus.ACTIVE,
    ) = room.copy(members = room.members.map { if (it.accountId == me) it.copy(role = role, status = status) else it })

    @Test
    fun canManageMembers_ownerOrAdminOfAGroup_may() {
        assertTrue(canManageMembers(withMe(group(alice), RoomMemberRole.OWNER), me))
        assertTrue(canManageMembers(withMe(group(alice), RoomMemberRole.ADMIN), me))
    }

    @Test
    fun canManageMembers_plainMember_mayNot() {
        assertFalse(canManageMembers(group(alice), me))
    }

    @Test
    fun canManageMembers_removedAdmin_mayNot() {
        assertFalse(canManageMembers(withMe(group(alice), RoomMemberRole.ADMIN, RoomMemberStatus.REMOVED), me))
    }

    @Test
    fun canManageMembers_directRoom_mayNot() {
        assertFalse(canManageMembers(withMe(dm(alice), RoomMemberRole.OWNER), me))
    }

    @Test
    fun canManageMembers_noLocalAccount_mayNot() {
        assertFalse(canManageMembers(group(alice), null))
    }
}
