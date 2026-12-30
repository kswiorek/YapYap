package org.yapyap.gui.platform.input

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import org.yapyap.gui.platform.DesktopOs
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** What a game controller's buttons and sticks are at, at one moment. */
internal data class ControllerState(
    /** The buttons held down, by the system's numbers. */
    val pressed: Set<Int>,
    /** Sticks, triggers and the like, each over its range of 65536. */
    val axes: List<Int>,
)

/** The state of every game controller connected now, by a name that stays the same while it is. */
internal typealias ControllerReader = () -> Map<String, ControllerState>

/**
 * Whether no game controller was used for [after], which the systems leave out of their idle time. Used means that a
 * button, or a stick by more than a worn one moves on its own, is not where it was at the last look. One that is only
 * connected is not used, nor is a switch that stays on, as flight sticks have. True where nothing can be read.
 */
internal fun controllersIdle(
    after: Duration,
    config: InputConfig,
    time: TimeSource = TimeSource.Monotonic,
    read: ControllerReader,
): Flow<Boolean> = flow {
    var before = read()
    var used: TimeMark? = null
    while (true) {
        val now = read()
        if (now.any { (name, state) -> state.usedSince(before[name], config.controllerDrift) }) used = time.markNow()
        before = now
        emit(used.let { it == null || it.elapsedNow() >= after })
        delay(config.pollInterval)
    }
}.catch { emit(true) }

private fun ControllerState.usedSince(before: ControllerState?, drift: Int): Boolean =
    before != null && (pressed != before.pressed || axes.zip(before.axes).any { (now, then) -> abs(now - then) > drift })

/** How this system's controllers are read. */
internal fun systemControllers(): ControllerReader = when (DesktopOs.current) {
    DesktopOs.Windows -> WindowsControllers()
    DesktopOs.Linux -> LinuxControllers()
    DesktopOs.MacOs, DesktopOs.Other -> { -> emptyMap() }
}
