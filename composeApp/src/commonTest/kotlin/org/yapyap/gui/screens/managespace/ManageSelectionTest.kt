package org.yapyap.gui.screens.managespace

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid
import org.yapyap.gui.state.RoomFixtures.space
import org.yapyap.gui.state.SpaceDraft
import org.yapyap.orchestrator.runtime.space.SpaceRoleView
import org.yapyap.protocol.RoleId

class ManageSelectionTest {
    private val defaultId = RoleId(Uuid.random())
    private val modsId = RoleId(Uuid.random())

    private fun draft(): SpaceDraft = SpaceDraft.of(
        space(
            defaultRoleId = defaultId,
            roles = listOf(
                SpaceRoleView(defaultId, emptyMap(), emptyMap()),
                SpaceRoleView(modsId, mapOf("order" to "5"), emptyMap()),
            ),
        ),
    )

    @Test
    fun resolved_existingRole_staysSelected() {
        assertEquals(ManageSelection.Role(modsId), ManageSelection.Role(modsId).resolved(draft()))
        assertEquals(ManageSelection.Role(defaultId), ManageSelection.Role(defaultId).resolved(draft()))
    }

    @Test
    fun resolved_deletedRole_fallsBackToOverview() {
        val without = draft().withoutRole(modsId)

        assertEquals(ManageSelection.Overview, ManageSelection.Role(modsId).resolved(without))
    }

    @Test
    fun resolved_overview_staysOverview() {
        assertEquals(ManageSelection.Overview, ManageSelection.Overview.resolved(draft()))
    }

    @Test
    fun rebased_createdRole_followsItsPlaceToTheRealId() {
        val tempId = RoleId(Uuid.random())
        val realId = RoleId(Uuid.random())
        val before = draft().withNewRole(tempId, "New")
        val after = before.rebased(before.diff(), mapOf(tempId to realId))

        assertEquals(ManageSelection.Role(realId), ManageSelection.Role(tempId).rebased(before, after))
    }

    @Test
    fun rebased_defaultRoleAndOverview_areKept() {
        val before = draft()

        assertEquals(ManageSelection.Role(defaultId), ManageSelection.Role(defaultId).rebased(before, before))
        assertEquals(ManageSelection.Overview, ManageSelection.Overview.rebased(before, before))
    }

    @Test
    fun resolved_members_staysSelected() {
        assertEquals(ManageSelection.Members, ManageSelection.Members.resolved(draft()))
    }
}
