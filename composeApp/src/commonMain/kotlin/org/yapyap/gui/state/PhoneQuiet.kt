package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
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
@OptIn(ExperimentalCoroutinesApi::class)
internal fun phoneHoldsBack(
    prefs: Flow<NotificationPrefs>,
    activeElsewhere: StateFlow<Boolean>,
    wokenByPush: StateFlow<Boolean>,
    missingNewest: StateFlow<Set<RoomId>>,
    clock: () -> Duration = monotonicClock(),
): Flow<HeldBack> = combine(
    prefs,
    activeElsewhere,
    wokenByPush,
    prefs.map { it.readCatchUpWait }.distinctUntilChanged().flatMapLatest { catchingUp(missingNewest, it, clock) },
) { current, active, woken, fetching ->
    if (woken) HeldBack.NOTHING else HeldBack(all = quietForDesktop(current, active, woken), rooms = fetching)
}.distinctUntilChanged()

/** Whether a phone keeps quiet because its user is active on one of their desktops; never after a push wake. */
internal fun quietForDesktop(prefs: NotificationPrefs, activeElsewhere: Boolean, wokenByPush: Boolean): Boolean =
    prefs.quietWhileActiveOnPc && activeElsewhere && !wokenByPush
