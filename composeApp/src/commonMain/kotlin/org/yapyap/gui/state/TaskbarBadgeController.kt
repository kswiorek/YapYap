package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.yapyap.gui.session.TaskbarBadge
import org.yapyap.gui.session.TaskbarBadgeState

/**
 * The badge for the room list and the spaces' rooms: rooms with a mention win (count of them), otherwise any
 * unread room shows a dot. Muted rooms and hidden space rooms are ignored, matching the notifier, which stays
 * silent for them.
 */
fun taskbarBadgeFor(items: List<RoomListItem>, spaceRooms: List<SpaceRoomItem>): TaskbarBadgeState {
    val audible = items.filterNot { it.muted } + spaceRooms.filterNot { it.hidden || it.item.muted }.map { it.item }
    val mentioned = audible.count { it.mentionDot }
    return when {
        mentioned > 0 -> TaskbarBadgeState.Count(mentioned)
        audible.any { it.unread } -> TaskbarBadgeState.Dot
        else -> TaskbarBadgeState.None
    }
}

/** Keeps the taskbar badge in step with the room list and the spaces; clears it when the shell leaves composition. */
class TaskbarBadgeController(
    private val scope: CoroutineScope,
    private val items: Flow<List<RoomListItem>>,
    private val spaces: Flow<List<SpaceListItem>>,
    private val badge: TaskbarBadge,
) {
    fun start() {
        scope.launch {
            try {
                combine(items, spaces) { rooms, spaceList -> taskbarBadgeFor(rooms, spaceList.flatMap { it.rooms }) }
                    .distinctUntilChanged()
                    .collect { badge.show(it) }
            } finally {
                badge.show(TaskbarBadgeState.None)
            }
        }
    }
}
