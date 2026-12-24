package org.yapyap.orchestrator.space

import kotlinx.coroutines.CoroutineScope
import org.yapyap.protocol.SpaceId

/**
 * The crash and concurrency backstop of spaces (docs/modules/spaces/spaces.md §C.5): compares every linked
 * room with the desired state of its space and writes what the local account may author — as a room
 * admin every correction, as a member only its own joins and leaves. One per device.
 *
 * It runs at boot and after every commit of a control room or of a room that claims a space. Passes
 * never overlap: [reconcile] may also be called directly (the space service does after a control write).
 */
internal interface SpaceReconciler {
    /** Runs the boot pass over every space, then follows the room projector's commits. */
    fun start(scope: CoroutineScope)

    suspend fun stop()

    /** One pass over [spaceId]'s rooms; waits for a pass already running, so passes are mutually exclusive. */
    suspend fun reconcile(spaceId: SpaceId)
}
