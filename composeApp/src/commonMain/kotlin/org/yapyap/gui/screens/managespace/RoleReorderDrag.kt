package org.yapyap.gui.screens.managespace

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.yapyap.protocol.RoleId

/**
 * A custom role being dragged in the manage dialog's nav. The role follows the pointer by [offset] from its slot;
 * once it passes the middle of a neighbour, [move] reports one step and the caller moves the role in the draft, so
 * the list reorders under the pointer while the drag goes on. Item heights come from [report].
 */
internal class RoleReorderDrag {
    var dragged: RoleId? by mutableStateOf(null)
        private set

    /** How far the dragged role is drawn from its current slot, in pixels; positive is down. */
    var offset: Float by mutableFloatStateOf(0f)
        private set

    private val heights = HashMap<RoleId, Float>()

    fun report(roleId: RoleId, height: Float) {
        heights[roleId] = height
    }

    fun start(roleId: RoleId) {
        dragged = roleId
        offset = 0f
    }

    /**
     * Adds [dy] to the drag over the roles in [order]: -1 when the dragged role passed the middle of the one above
     * (it moves up one place), 1 for the one below, 0 otherwise. The offset is rebased on the new slot.
     */
    fun move(dy: Float, order: List<RoleId>): Int {
        val roleId = dragged ?: return 0
        val index = order.indexOf(roleId)
        if (index < 0) return 0
        offset += dy
        val below = order.getOrNull(index + 1)?.let { heights[it] }
        if (offset > 0 && below != null && offset > below / 2) {
            offset -= below
            return 1
        }
        val above = order.getOrNull(index - 1)?.let { heights[it] }
        if (offset < 0 && above != null && -offset > above / 2) {
            offset += above
            return -1
        }
        return 0
    }

    fun finish() {
        dragged = null
        offset = 0f
    }
}
