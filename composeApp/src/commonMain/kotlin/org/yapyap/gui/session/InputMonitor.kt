package org.yapyap.gui.session

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import org.yapyap.gui.prefs.NotificationPrefs
import kotlin.time.Duration

/**
 * Whether somebody uses the computer this runs on (docs/mobile/push-notifications.md §5.1). Only a desktop has one: a
 * phone in use has the app on its screen, or its own notifications do the rest.
 */
interface InputMonitor {
    /**
     * Whether there was no input for [after]: anywhere on the computer where the system tells, otherwise in this app.
     * The current state comes first.
     */
    fun idle(after: Duration): Flow<Boolean>

    /** Whether the screen is locked; false throughout where the system doesn't tell. The current state comes first. */
    val locked: Flow<Boolean>
}

/** Whether the user is away from the computer [monitor] watches, by what [prefs] count as away. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun userAway(monitor: InputMonitor, prefs: Flow<NotificationPrefs>): Flow<Boolean> = combine(
    prefs.map { it.awayAfter }.distinctUntilChanged().flatMapLatest(monitor::idle),
    monitor.locked,
    prefs.map { it.lockCountsAsAway }.distinctUntilChanged(),
) { idle, locked, lockCounts -> idle || (locked && lockCounts) }.distinctUntilChanged()
