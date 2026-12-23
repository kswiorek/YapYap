package org.yapyap.gui.state

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transformLatest
import org.yapyap.protocol.RoomId
import kotlin.time.Duration

/**
 * The rooms still counted as fetching their newest messages: each room of [missing] for the first [window] of its time
 * there.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun catchingUp(
    missing: Flow<Set<RoomId>>,
    window: Duration,
    clock: () -> Duration = monotonicClock(),
): Flow<Set<RoomId>> {
    val since = mutableMapOf<RoomId, Duration>()
    return missing.transformLatest { rooms ->
        since.keys.retainAll(rooms)
        rooms.forEach { since.getOrPut(it, clock) }
        while (true) {
            val now = clock()
            val left = since.mapValues { (_, start) -> start + window - now }.filterValues { it > Duration.ZERO }
            emit(left.keys)
            delay(left.values.minOrNull() ?: break)
        }
    }
}
