package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.yapyap.gui.session.TaskbarBadge
import org.yapyap.gui.session.TaskbarBadgeState

/**
 * The badge for the unified room list: rooms with a mention win (count of them), otherwise any unread room shows a
 * dot. Muted and hidden rooms and rooms off the Main list are ignored, matching the notifier, which stays silent for them.
 */
fun taskbarBadgeFor(items: List<RoomListItem>): TaskbarBadgeState {
    val audible = items.filter { it.placement == RoomPlacement.MAIN && !it.hidden && !it.muted }
    val mentioned = audible.count { it.mentionDot }
    return when {
        mentioned > 0 -> TaskbarBadgeState.Count(mentioned)
        audible.any { it.unread } -> TaskbarBadgeState.Dot
        else -> TaskbarBadgeState.None
    }
}

/** Keeps the taskbar badge in step with the room list; clears it when the shell leaves composition. */
class TaskbarBadgeController(
    private val scope: CoroutineScope,
    private val items: Flow<List<RoomListItem>>,
    private val badge: TaskbarBadge,
) {
    fun start() {
        scope.launch {
            try {
                items.map(::taskbarBadgeFor)
                    .distinctUntilChanged()
                    .collect { badge.show(it) }
            } finally {
                badge.show(TaskbarBadgeState.None)
            }
        }
    }
}
