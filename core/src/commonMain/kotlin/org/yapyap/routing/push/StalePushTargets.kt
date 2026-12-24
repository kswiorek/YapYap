package org.yapyap.routing.push

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PushTarget

/**
 * Push targets a push service called unregistered (`PushSendResult.TokenUnregistered`). Such a target isn't pushed
 * again until its device publishes a different one, which no longer matches. One entry per device, in memory only:
 * after a restart the first wake finds out again.
 */
internal class StalePushTargets {
    private val lock = Mutex()
    private val stale = mutableMapOf<PeerId, PushTarget>()

    suspend fun isStale(device: PeerId, target: PushTarget): Boolean = lock.withLock { stale[device] == target }

    suspend fun markStale(device: PeerId, target: PushTarget) {
        lock.withLock { stale[device] = target }
    }
}
