package org.yapyap.orchestrator.sync

import kotlinx.coroutines.CoroutineScope

/**
 * Pushes a room's history to an account that just became a member of it (docs/modules/room events.md §6, docs/modules/spaces/spaces.md
 * §C.8). The new member's device holds nothing of the room, or only what it held before a removal, and its membership
 * node is an orphan that folds nothing until every ancestor has arrived; the push makes that history arrive in one
 * round trip, and the gap pull is the backup.
 */
internal interface RoomHistoryPush {
    fun start(scope: CoroutineScope)

    suspend fun stop()
}
