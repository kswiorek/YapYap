package org.yapyap.gui.screens.shell

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.yapyap.gui.session.runGuarded

/** The distance from the end when it cannot be told: the rows between were never scrolled past. */
private const val FAR = Int.MAX_VALUE

/**
 * Whether a message list follows its end. Only a scroll changes the answer: a list whose rows did not move but whose
 * content grew (a new message, a picture that loaded, the soft keyboard taking room) follows as it did before.
 *
 * Both answers are about the present: they are false while newer messages are not loaded, unless the view is on its
 * way there ([follow]).
 */
internal class EndFollowState {
    /** The list is scrolled to its very end, and stays there when its content grows. */
    var pinnedToEnd by mutableStateOf(true)
        private set

    /**
     * The list is within half its height of the end, so a new message brings it down: what was in the lower half of
     * the view is still in view then. Further up the reader keeps their place.
     */
    var nearEnd by mutableStateOf(true)
        private set

    private var distance = 0
    private var rows: List<RowPlace> = emptyList()

    /** The view goes to the present: follow the end from here on, though the list is not there yet. */
    fun follow() {
        distance = 0
        pinnedToEnd = true
        nearEnd = true
    }

    /**
     * Scrolls to the very end and follows it. Scrolling to the last row alone shows that row's top, and the newest
     * group can be taller than the list: a run of messages from one author, or any group once the soft keyboard has
     * made the list short.
     */
    suspend fun scrollToEnd(list: LazyListState) {
        follow()
        runGuarded {
            do {
                val last = maxOf(0, list.layoutInfo.totalItemsCount - 1)
                list.scrollToItem(last)
                // The scroll lays the list out, which can bring in rows the count did not have yet.
            } while (list.layoutInfo.totalItemsCount - 1 > last)
            val hidden = hiddenBelow(list.layoutInfo) ?: 0
            if (hidden > 0) list.scrollBy(hidden.toFloat())
            rows = rowsOf(list.layoutInfo)
        }
    }

    /** Reads the place from the layout alone, after a jump or once the last page of newer messages is in. */
    fun measure(list: LazyListState, atPresent: Boolean) {
        rows = rowsOf(list.layoutInfo)
        place(list.layoutInfo, if (list.canScrollForward) hiddenBelow(list.layoutInfo) ?: FAR else 0, atPresent)
    }

    /**
     * Takes in a new layout. Returns whether the list was at its end and its content grew past it, so that it has to
     * be scrolled to the end again.
     */
    fun onLayout(layout: LazyListLayoutInfo, canScrollForward: Boolean, atPresent: Boolean): Boolean {
        if (layout.visibleItemsInfo.isEmpty()) return false
        val before = rows
        rows = rowsOf(layout)
        val moved = movedBetween(before, rows)
        // No row in common before the present is loaded: the window was reloaded, not scrolled.
        val scrolled = before.isNotEmpty() && moved != 0 && (moved != null || atPresent)
        if (!scrolled) return pinnedToEnd && atPresent && canScrollForward
        val newDistance = when {
            !canScrollForward -> 0
            else -> hiddenBelow(layout) ?: if (moved == null || distance == FAR) FAR else maxOf(1, distance + moved)
        }
        place(layout, newDistance, atPresent)
        return false
    }

    private fun place(layout: LazyListLayoutInfo, newDistance: Int, atPresent: Boolean) {
        distance = newDistance
        pinnedToEnd = atPresent && newDistance == 0
        nearEnd = atPresent && newDistance <= layout.viewportSize.height / 2
    }

    /** How far the rows moved down the view, or null when the two layouts have no row in common. */
    private fun movedBetween(before: List<RowPlace>, now: List<RowPlace>): Int? {
        val offsets = before.associate { it.key to it.offset }
        now.firstOrNull { it.key in offsets }?.let { return it.offset - offsets.getValue(it.key) }
        // A message group is keyed by its newest message, so one that fills the view changes key as it grows.
        val first = before.firstOrNull() ?: return null
        return if (first.index == now.first().index && first.offset == now.first().offset) 0 else null
    }

    private fun rowsOf(layout: LazyListLayoutInfo): List<RowPlace> =
        layout.visibleItemsInfo.map { RowPlace(it.key, it.index, it.offset) }

    /** How much of the list is below the view, or null when the last row is not in view. */
    private fun hiddenBelow(layout: LazyListLayoutInfo): Int? =
        layout.visibleItemsInfo.lastOrNull()
            ?.takeIf { it.index == layout.totalItemsCount - 1 }
            ?.let { it.offset + it.size - layout.viewportEndOffset }
}

private data class RowPlace(val key: Any, val index: Int, val offset: Int)

@Composable
internal fun rememberEndFollowState(key: Any? = Unit): EndFollowState = remember(key) { EndFollowState() }
