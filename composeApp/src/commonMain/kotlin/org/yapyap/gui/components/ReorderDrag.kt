package org.yapyap.gui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * An item of a keyed list being dragged, such as a custom role in the manage dialog's nav or a room in the space pane.
 * The item follows the pointer by [offset] from its slot; once it passes the middle of a neighbour, [move] reports one
 * step and the caller moves the item in its draft, so the list reorders under the pointer while the drag goes on.
 * Item heights come from [report].
 */
internal class ReorderDrag<K : Any> {
    var dragged: K? by mutableStateOf(null)
        private set

    /** How far the dragged item is drawn from its current slot, in pixels; positive is down. */
    var offset: Float by mutableFloatStateOf(0f)
        private set

    private val heights = HashMap<K, Float>()

    fun report(key: K, height: Float) {
        heights[key] = height
    }

    fun start(key: K) {
        dragged = key
        offset = 0f
    }

    /**
     * Adds [dy] to the drag over the items in [order]: -1 when the dragged item passed the middle of the one above
     * (it moves up one place), 1 for the one below, 0 otherwise. The offset is rebased on the new slot.
     */
    fun move(dy: Float, order: List<K>): Int {
        val key = dragged ?: return 0
        val index = order.indexOf(key)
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
