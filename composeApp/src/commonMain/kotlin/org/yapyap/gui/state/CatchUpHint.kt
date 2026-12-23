package org.yapyap.gui.state

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transformLatest
import org.yapyap.protocol.RoomId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** How long a chat says that it is still fetching its newest messages; the fetching goes on after it. */
internal val CATCH_UP_HINT_WINDOW = 2.minutes

/**
 * The rooms whose chat says that newer messages are on their way: each room of [missing] for the first
 * [CATCH_UP_HINT_WINDOW] of its time there, however often its chat is opened meanwhile.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun catchUpHints(missing: Flow<Set<RoomId>>, clock: () -> Duration = monotonicClock()): Flow<Set<RoomId>> {
    val since = mutableMapOf<RoomId, Duration>()
    return missing.transformLatest { rooms ->
        since.keys.retainAll(rooms)
        rooms.forEach { since.getOrPut(it, clock) }
        while (true) {
            val now = clock()
            val left = since.mapValues { (_, start) -> start + CATCH_UP_HINT_WINDOW - now }.filterValues { it > Duration.ZERO }
            emit(left.keys)
            delay(left.values.minOrNull() ?: break)
        }
    }
}
