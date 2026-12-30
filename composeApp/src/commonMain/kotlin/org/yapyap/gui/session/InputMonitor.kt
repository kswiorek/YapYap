package org.yapyap.gui.session

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import org.yapyap.gui.prefs.AwayPrefs
import org.yapyap.orchestrator.DeviceUse
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import kotlin.time.Duration

/**
 * Whether somebody uses the computer this runs on (docs/modules/mobile/push-notifications.md §5.1). Only a desktop has one: a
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

/** How the computer [monitor] watches is used, with whatever window; [prefs] say what counts as nobody being there. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun desktopUse(monitor: InputMonitor, prefs: Flow<AwayPrefs>): Flow<DeviceUse> = combine(
    prefs.map { it.awayAfter }.distinctUntilChanged().flatMapLatest(monitor::idle),
    monitor.locked,
    prefs.map { it.lockCountsAsAway }.distinctUntilChanged(),
) { idle, locked, lockCounts ->
    when {
        locked && lockCounts -> DeviceUse.LOCKED
        idle -> DeviceUse.IDLE
        else -> DeviceUse.IN_USE
    }
}.distinctUntilChanged()

/** How a phone is used, by whether the app is [onScreen]. */
internal fun phoneUse(onScreen: Flow<Boolean>): Flow<DeviceUse> =
    onScreen.map { if (it) DeviceUse.IN_USE else DeviceUse.BACKGROUND }

/** Tells the core how this device is used: at first, so that a restarted node knows, and at every change. */
internal suspend fun reportUse(use: Flow<DeviceUse>, runtime: OrchestratorRuntime) = use.collect(runtime::reportDeviceUse)
