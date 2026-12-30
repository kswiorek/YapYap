package org.yapyap.gui.platform.input

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import org.yapyap.gui.session.InputMonitor
import org.yapyap.gui.session.runGuarded
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import org.yapyap.gui.platform.DesktopOs

/** One way to learn that nobody touches the computer. */
internal interface IdleSource {
    /** Whether this way works here; asked before each use, off the main thread. */
    suspend fun available(): Boolean

    /** [InputMonitor.idle]; throws when the source stops working. */
    fun idle(after: Duration): Flow<Boolean>
}

/** How the desktop's input and lock are watched. */
internal data class InputConfig(
    /** How often a system that must be asked is asked, once the user is idle or for anything that may change at any time. */
    val pollInterval: Duration = 5.seconds,
    /** How long until a source that didn't work is tried again, and until a lock state only signalled is asked for. */
    val retryAfter: Duration = 1.minutes,
    /** How far a controller's stick may move on its own, of a range of 65536. */
    val controllerDrift: Int = 4096,
)

/**
 * [InputMonitor] over the first of [idleSources] that works, chosen again whenever the one in use fails, and
 * [fallback] while none does. What [locked] said last holds while it is asked again after a failure; the screen counts
 * as unlocked when that fails too. Nobody is idle who uses one of the [controllers], which no source knows of.
 */
internal class DesktopInputMonitor(
    private val idleSources: List<IdleSource>,
    private val fallback: IdleSource,
    locked: Flow<Boolean>,
    private val config: InputConfig = InputConfig(),
    private val controllers: ControllerReader = { emptyMap() },
) : InputMonitor {
    override fun idle(after: Duration): Flow<Boolean> =
        combine(systemIdle(after), controllersIdle(after, config, read = controllers)) { system, noController ->
            system && noController
        }.distinctUntilChanged().flowOn(Dispatchers.IO)

    private fun systemIdle(after: Duration): Flow<Boolean> = channelFlow {
        // Runs until a source has something to say: started anew each time, it would never find anyone idle.
        var standIn: Job? = null
        while (true) {
            val worked = idleSources.any { source ->
                var told = false
                if (runGuarded { source.available() }.getOrDefault(false)) {
                    source.idle(after).catch { }.collect { idle ->
                        told = true
                        standIn?.cancelAndJoin()
                        standIn = null
                        send(idle)
                    }
                }
                told
            }
            if (!worked && standIn == null) standIn = launch { fallback.idle(after).collect { send(it) } }
            delay(if (worked) config.pollInterval else config.retryAfter)
        }
    }

    override val locked: Flow<Boolean> = flow {
        while (true) {
            var told = false
            locked.catch { }.collect {
                told = true
                emit(it)
            }
            if (!told) emit(false)
            delay(config.retryAfter)
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)
}

/** The monitor for the system this runs on. */
fun desktopInputMonitor(): InputMonitor {
    val config = InputConfig()
    val (sources, locked) = when (DesktopOs.current) {
        DesktopOs.Windows -> listOf(WindowsIdle(config)) to windowsLocked(config)
        DesktopOs.Linux ->
            listOf(GnomeIdle(config), WaylandIdle.ofSession(here = AppInputIdle), KdeIdle(config)) to screenSaverLocked(config)

        DesktopOs.MacOs, DesktopOs.Other -> emptyList<IdleSource>() to flowOf(false)
    }
    return DesktopInputMonitor(sources, AppInputIdle, locked, config, systemControllers())
}

/** [InputMonitor.idle] from [idleTime], the time since the last input. It is asked when that could reach [after]. */
internal fun polledIdle(after: Duration, config: InputConfig, idleTime: suspend () -> Duration): Flow<Boolean> = flow {
    while (true) {
        val idle = idleTime()
        emit(idle >= after)
        delay(maxOf(after - idle, config.pollInterval))
    }
}
