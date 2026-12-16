package org.yapyap.gui.screens.managespace

import org.yapyap.gui.state.SpaceDraft
import org.yapyap.protocol.RoleId

/** What the manage dialog's nav has selected: the space's overview, one role (the default role included) or the members. */
internal sealed interface ManageSelection {
    data object Overview : ManageSelection

    data object Members : ManageSelection

    data class Role(val roleId: RoleId) : ManageSelection

    /** This selection against [draft]: a role the draft no longer has (deleted, or reset away) falls back to the overview. */
    fun resolved(draft: SpaceDraft): ManageSelection =
        if (this is Role && draft.role(roleId) == null) Overview else this

    /**
     * This selection after [before] was rebased into [after] by a save that stopped part-way: a created role gets its real
     * id, so a selected custom role follows its place in the list.
     */
    fun rebased(before: SpaceDraft, after: SpaceDraft): ManageSelection {
        if (this !is Role) return this
        val index = before.roles.indexOfFirst { it.roleId == roleId }
        val moved = after.roles.getOrNull(index)
        return if (moved == null) this else Role(moved.roleId)
    }
}
