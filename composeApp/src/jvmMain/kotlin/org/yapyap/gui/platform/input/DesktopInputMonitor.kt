package org.yapyap.gui.platform.input

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import org.yapyap.gui.session.InputMonitor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** One way to learn that nobody touches the computer. */
internal interface IdleSource {
    /** Whether this way works here; asked before each use, off the main thread. */
    suspend fun available(): Boolean

    /** [InputMonitor.idle]; throws when the source stops working. */
    fun idle(after: Duration): Flow<Boolean>
}

/**
 * [InputMonitor] over the first of [idleSources] that works, and [fallback] when none does or the one in use fails. The
 * screen counts as unlocked once [locked] fails.
 */
internal class DesktopInputMonitor(
    private val idleSources: List<IdleSource>,
    private val fallback: IdleSource,
    locked: Flow<Boolean>,
) : InputMonitor {
    override fun idle(after: Duration): Flow<Boolean> = flow {
        val source = idleSources.firstOrNull { it.available() } ?: fallback
        emitAll(source.idle(after).catch { emitAll(fallback.idle(after)) })
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    override val locked: Flow<Boolean> = locked
        .catch { emit(false) }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)
}

/** The monitor for the system this runs on. */
fun desktopInputMonitor(): InputMonitor {
    val os = System.getProperty("os.name").orEmpty()
    return when {
        os.startsWith("Windows") -> DesktopInputMonitor(listOf(WindowsIdle), AppInputIdle, windowsLocked())
        os.startsWith("Linux") ->
            DesktopInputMonitor(listOf(GnomeIdle, WaylandIdle.ofSession(), KdeIdle), AppInputIdle, screenSaverLocked())

        else -> DesktopInputMonitor(emptyList(), AppInputIdle, flowOf(false))
    }
}

/** How often a system that must be asked is asked, once the user is idle or for anything that may change at any time. */
internal val INPUT_POLL_INTERVAL = 5.seconds

/** [InputMonitor.idle] from [idleTime], the time since the last input. It is asked when that could reach [after]. */
internal fun polledIdle(after: Duration, idleTime: suspend () -> Duration): Flow<Boolean> = flow {
    while (true) {
        val idle = idleTime()
        emit(idle >= after)
        delay(if (idle >= after) INPUT_POLL_INTERVAL else maxOf(after - idle, MIN_POLL_DELAY))
    }
}

private val MIN_POLL_DELAY = 1.seconds
