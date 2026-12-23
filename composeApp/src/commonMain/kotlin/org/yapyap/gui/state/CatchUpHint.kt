package org.yapyap.gui.state

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transformLatest
import org.yapyap.protocol.RoomId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** How long a chat says that it is still fetching its newest messages; the fetching goes on after it. */
internal val CATCH_UP_HINT_WINDOW = 2.minutes

/** How long a phone holds a room's notification back while it is still fetching the room's newest messages. */
internal val READ_CATCH_UP_WAIT = 10.seconds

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
