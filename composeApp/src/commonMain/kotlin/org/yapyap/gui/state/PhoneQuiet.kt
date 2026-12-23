package org.yapyap.gui.state

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.yapyap.gui.prefs.NotificationPrefs
import org.yapyap.protocol.RoomId
import kotlin.time.Duration

/** Which rooms' notifications wait for now: [all] of them, or those in [rooms]. */
data class HeldBack(val all: Boolean, val rooms: Set<RoomId>) {
    fun holds(roomId: RoomId): Boolean = all || roomId in rooms

    companion object {
        val NOTHING = HeldBack(all = false, rooms = emptySet())
    }
}

/**
 * What a phone holds back (docs/mobile/push-notifications.md §3.3): everything while the user is active on one of their
 * desktops, if they want that, and a room whose newest messages are still coming, since those may turn out to be read
 * already. After a push wake nothing waits: whoever sent it found the user nowhere else.
 */
internal fun phoneHoldsBack(
    prefs: Flow<NotificationPrefs>,
    activeElsewhere: StateFlow<Boolean>,
    wokenByPush: StateFlow<Boolean>,
    missingNewest: StateFlow<Set<RoomId>>,
    clock: () -> Duration = monotonicClock(),
): Flow<HeldBack> = combine(
    prefs.map { it.quietWhileActiveOnPc }.distinctUntilChanged(),
    activeElsewhere,
    wokenByPush,
    catchingUp(missingNewest, READ_CATCH_UP_WAIT, clock),
) { quiet, active, woken, fetching ->
    if (woken) HeldBack.NOTHING else HeldBack(all = quiet && active, rooms = fetching)
}.distinctUntilChanged()
