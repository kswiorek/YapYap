package org.yapyap.orchestrator.space

import kotlinx.coroutines.CoroutineScope

/**
 * Pushes a space's control history to its new members (docs/spaces/spaces.md §C.8). A joiner chains its control-room
 * `MemberJoin` on an offer's parents and holds nothing of the control room, and the space stays invisible to it until
 * that history folds there; the push makes it arrive in one round trip, and frontier sync is the backup.
 */
internal interface SpaceHistoryPush {
    fun start(scope: CoroutineScope)

    suspend fun stop()
}
