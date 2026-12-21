package org.yapyap

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.yapyap.gui.prefs.BackgroundMode
import org.yapyap.gui.prefs.UiPreferences
import org.yapyap.gui.session.ActiveCall
import org.yapyap.gui.session.RingingCall
import org.yapyap.orchestrator.OrchestratorState
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/**
 * Runs the node in the background as the user's [BackgroundMode] says.
 *
 * - **Always on:** [NodeService] runs while the node does: started when the node is Running, or when the app leaves
 *   the screen while it boots, and stopped when it settles anywhere else, so a device without an account never shows
 *   it.
 * - **Periodic:** no resident service. The node runs while the app is on screen and for [LINGER] after it leaves, then
 *   stops; [SyncWorker] boots it, with a network, for [SYNC_WINDOW] every 15 minutes at best (JobScheduler may hold a
 *   run up to 31 minutes more to batch it, Doze longer). Android freezes a process that has nothing on screen and no
 *   running work, so the linger runs in a worker too ([LingerWorker]); the node stops when the last of these holds
 *   ends while the app is off screen, and no call rings. A call runs [NodeService] and holds the node until it ends;
 *   the node then lingers as after the app leaves the screen.
 * - **Push:** as periodic, and a push wake ([onPushWake]) holds the node for [SYNC_WINDOW] too.
 *
 * In every mode [NodeService] follows the call itself, recording through it. When the push gateway's Firebase project
 * changed ([restartPending]), the process ends once the node has stopped with nothing else to do, since Firebase
 * changes project only in a new process (P0); its next start registers under the new one.
 */
class BackgroundRunner(
    private val scope: CoroutineScope,
    private val prefs: StateFlow<UiPreferences>,
    private val windowFocused: StateFlow<Boolean>,
    private val calls: StateFlow<ActiveCall?>,
    private val ringing: StateFlow<RingingCall?>,
    private val node: BackgroundNode,
    private val platform: BackgroundPlatform,
    private val restartPending: () -> Boolean,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    private val holds = AtomicInteger()
    private val lock = Any()

    @Volatile
    private var lingerUntil: ComparableTimeMark = timeSource.markNow()

    /** The end of the last wake window; passed already before the first wake. Under [lock]. */
    private var wakeUntil: ComparableTimeMark = timeSource.markNow()

    /** A wake window is open: from the wake that opened it until its hold sees its end pass. Under [lock]. */
    private var waking = false

    private val mode: BackgroundMode get() = prefs.value.notifications.background

    fun start() {
        scope.launch {
            prefs.map { it.notifications.background }.distinctUntilChanged()
                .collectLatest { mode ->
                    when (mode) {
                        BackgroundMode.ALWAYS_ON -> keepServiceWithNode()
                        BackgroundMode.PERIODIC, BackgroundMode.PUSH -> runWhileOnScreen()
                    }
                }
        }
    }

    /** [SyncWorker]'s run: boots the node and holds it for [SYNC_WINDOW]. */
    suspend fun syncWindow() {
        hold {
            node.startIfStopped()
            delay(SYNC_WINDOW)
        }
    }

    /**
     * A push woke this device ([YapUnifiedPushService], and the play flavor's FCM service): something waits for it to
     * sync. Called on the delivering service's thread (FCM's own executor, the main thread for UnifiedPush), inside the
     * short window a high-priority FCM message gives the app to start its foreground service.
     *
     * It opens a wake window of [SYNC_WINDOW], or moves the end of the open one to a full window from now, so that a
     * burst of wakes costs one boot. [NodeService] keeps the process, and its network in Doze, through the window.
     * When Android refuses the service a start from the background (a UnifiedPush distributor that didn't raise the
     * app to the foreground, an FCM message delivered at normal priority), an expedited [PushWakeWorker] holds the
     * window instead (P0). A wake is ignored while the app is on screen with its node running; in the always-on mode
     * it only makes sure the node service runs.
     */
    fun onPushWake(): PushWakeHandling {
        if (mode == BackgroundMode.ALWAYS_ON) {
            platform.startNodeService()
            return PushWakeHandling.ALWAYS_ON
        }
        if (windowFocused.value && node.orchestrators.value?.state?.value == OrchestratorState.Running) {
            return PushWakeHandling.IGNORED
        }
        synchronized(lock) {
            wakeUntil = timeSource.markNow() + SYNC_WINDOW
            if (waking) return PushWakeHandling.EXTENDED
            waking = true
        }
        if (!platform.startNodeService()) {
            platform.scheduleWake()
            return PushWakeHandling.WORKER
        }
        scope.launch {
            try {
                wakeWindow()
            } finally {
                stopServiceUnlessWanted()
            }
        }
        return PushWakeHandling.SERVICE
    }

    /**
     * Boots the node and holds it until the wake window ends: [PushWakeWorker]'s run, or the one beside [NodeService].
     * The window lasts at least [SYNC_WINDOW] from here, so a run WorkManager starts late (it waited for a network) or
     * again (it was stopped, or the process died) still syncs.
     */
    suspend fun wakeWindow() {
        synchronized(lock) {
            waking = true
            val full = timeSource.markNow() + SYNC_WINDOW
            if (wakeUntil < full) wakeUntil = full
        }
        try {
            hold {
                node.startIfStopped()
                while (true) {
                    // Decided under the lock, so a wake either moves this window's end or opens the next one.
                    val left = synchronized(lock) {
                        (-wakeUntil.elapsedNow()).also { left -> if (left <= Duration.ZERO) waking = false }
                    }
                    if (left <= Duration.ZERO) break
                    delay(left)
                }
            }
        } catch (e: CancellationException) {
            synchronized(lock) { waking = false }
            throw e
        }
    }

    /**
     * [LingerWorker]'s run: holds the node until [LINGER] after the app last left the screen, whatever its state, since
     * a boot asked for just before may still be waiting for a stop to finish.
     */
    suspend fun linger() {
        hold {
            while (lingerUntil.hasNotPassedNow()) delay(-lingerUntil.elapsedNow())
        }
    }

    /** Whether [NodeService] has something to run for: the always-on mode, a call, or a wake window. */
    fun serviceWanted(): Boolean =
        mode == BackgroundMode.ALWAYS_ON || calls.value != null || synchronized(lock) { waking }

    /** Whether Android should start [NodeService] again after the process dies: only in the always-on mode. */
    fun serviceSticky(): Boolean = mode == BackgroundMode.ALWAYS_ON

    private suspend fun keepServiceWithNode() {
        platform.cancelPeriodicSync()
        platform.cancelLinger()
        // The first value is where the app already is, not a move.
        val appLeaves = windowFocused.drop(1).filter { onScreen -> !onScreen }
        node.orchestrators.filterNotNull().collectLatest { orchestrator ->
            // One collector judging by the state as it runs, so a leave never undoes a later settle.
            merge(orchestrator.state.map { false }, appLeaves.map { true }).collect { appLeft ->
                when (orchestrator.state.value) {
                    OrchestratorState.Running -> if (!appLeft) platform.startNodeService()

                    // Android 12+ refuses to start the service from the background without the battery exemption,
                    // but still allows it just after the app leaves the screen, so a boot the app leaves gets it then.
                    OrchestratorState.Created, OrchestratorState.Starting -> if (appLeft) platform.startNodeService()

                    OrchestratorState.SetupRequired, is OrchestratorState.ResetRequired,
                    is OrchestratorState.Failed, OrchestratorState.Stopped,
                        -> platform.stopNodeService()

                    OrchestratorState.Stopping -> Unit
                }
            }
        }
    }

    private suspend fun runWhileOnScreen(): Unit = coroutineScope {
        // A call or a wake window may be running the service already.
        stopServiceUnlessWanted()
        platform.schedulePeriodicSync()
        launch { serviceThroughCalls() }
        var wasOnScreen = windowFocused.value
        windowFocused.collect { onScreen ->
            if (onScreen) {
                node.startIfStopped()
            } else if (wasOnScreen) {
                lingerFromNow()
            }
            wasOnScreen = onScreen
        }
    }

    /**
     * Calls off the always-on mode: one runs [NodeService] (started on screen, where calls are joined), which keeps the
     * process alive for it; [nodeUnwanted] keeps the node. When it ends off screen, the node lingers.
     */
    private suspend fun serviceThroughCalls() {
        var wasInCall = false
        calls.map { it != null }.distinctUntilChanged().collect { inCall ->
            if (inCall) {
                platform.startNodeService()
            } else if (wasInCall) {
                stopServiceUnlessWanted()
                if (!windowFocused.value) lingerFromNow()
            }
            wasInCall = inCall
        }
    }

    /** Judged under [lock], so a wake that opens a window between the judgement and the stop is not stopped. */
    private fun stopServiceUnlessWanted() {
        synchronized(lock) {
            if (!serviceWanted()) platform.stopNodeService()
        }
    }

    private fun lingerFromNow() {
        lingerUntil = timeSource.markNow() + LINGER
        platform.scheduleLinger()
    }

    /**
     * Runs [block] and waits for a call ringing here to be answered or stop ringing (the core's ring window), then
     * stops the node if no other hold is left, no call runs, the mode is not always on and the app is off screen, all
     * judged under the session's lifecycle lock, when the stop would run.
     */
    private suspend fun hold(block: suspend () -> Unit) {
        holds.incrementAndGet()
        try {
            block()
            ringing.first { it == null }
        } finally {
            if (holds.decrementAndGet() == 0) withContext(NonCancellable) { stopIfUnwanted() }
        }
    }

    private suspend fun stopIfUnwanted() {
        node.stopNode(::nodeUnwanted)
        if (restartPending() && nodeUnwanted() && !serviceWanted()) platform.endProcess()
    }

    private fun nodeUnwanted(): Boolean =
        holds.get() == 0 && calls.value == null && mode != BackgroundMode.ALWAYS_ON && !windowFocused.value

    companion object {
        /** How long the node stays up after the app leaves the screen, so that a quick switch away costs no restart. */
        val LINGER = 1.minutes

        /**
         * How long a periodic run or a push wake keeps the node up: boot, Tor, then pulling what arrived while it was
         * stopped (5 s on the emulator with Tor's state cached; after a push wake the waiting message was in 4.9 to
         * 6.4 s and the node could be dialled within 16 s, docs/mobile/push-notifications.md, Spike Findings), well
         * inside the 5-minute timeout JobScheduler gave each periodic run. Whether a wake's window can be shorter is
         * measured on real phones (docs/mobile/push-notifications.md, P9 Status).
         */
        val SYNC_WINDOW = 3.minutes
    }
}
