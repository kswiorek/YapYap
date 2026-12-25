package org.yapyap

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.yapyap.gui.prefs.BackgroundMode
import org.yapyap.gui.prefs.UiPreferences
import org.yapyap.gui.session.ActiveCall
import org.yapyap.gui.session.RingingCall
import org.yapyap.orchestrator.OrchestratorState
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.TimeSource

/**
 * Runs the node in the background as the user's [BackgroundMode] says.
 *
 * - **Always on:** [NodeService] runs while the node does: started when the node is Running, or when the app leaves
 *   the screen while it boots, and stopped when it settles anywhere else, so a device without an account never shows
 *   it.
 * - **Periodic:** no resident service. The node runs while the app is on screen, and off screen for as long as it is
 *   busy: [IdleTimer] ends a run once nothing a user would miss came or went for a while. [SyncWorker] starts such a
 *   run, with a network, every 15 minutes at best (JobScheduler may hold it up to 31 minutes more to batch it, Doze
 *   longer). Android freezes a process that has nothing on screen and no running work, so the run that begins as the
 *   app leaves the screen is a worker's too ([LingerWorker]). The node stops when the last run ends while the app is
 *   off screen. A call runs [NodeService] and holds the node until it ends; the node then goes on as after the app
 *   leaves the screen.
 * - **Push:** as periodic, and a push wake ([onPushWake]) starts a run ([PushWakeWorker]) too. [NodeService] runs
 *   until its messages are in, since some phones freeze an app that has only a job seconds after the push, before Tor
 *   connects.
 *
 * In every mode [NodeService] follows the call itself, recording through it. When the push gateway's Firebase project
 * changed ([restartPending]), the process ends once the node has stopped with nothing else to do, since Firebase
 * changes project only in a new process; its next start registers under the new one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundRunner(
    private val scope: CoroutineScope,
    private val prefs: StateFlow<UiPreferences>,
    private val windowFocused: StateFlow<Boolean>,
    private val calls: StateFlow<ActiveCall?>,
    private val ringing: StateFlow<RingingCall?>,
    private val node: BackgroundNode,
    private val platform: BackgroundPlatform,
    private val restartPending: () -> Boolean,
    private val times: IdleTimes = IdleTimes(),
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    private val holds = AtomicInteger()
    private val lock = Any()

    /** Counted up by a wake and by leaving the app: every run's timer starts again. Changed under [lock]. */
    private val restarts = MutableStateFlow(0)

    /** The runs whose timer still runs, by the worker that made them. */
    private val wakeRuns = RunCount()
    private val lingerRuns = RunCount()

    /** Whether a wake in the always-on mode still counts. Under [lock]. */
    private var alwaysOnWoken = false

    /** A [PushWakeWorker] was asked for and hasn't started. Under [lock]. */
    private var wakeAsked = false

    /** A push wake wants [NodeService]: its messages are not in, and neither is its run over nor its worker overdue. Under [lock]. */
    private var wakeWantsService = false

    /** Counted up each time a wake starts [NodeService], so that what an earlier one waited for doesn't end it. Changed under [lock]. */
    private val serviceWakes = MutableStateFlow(0)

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

    /** [SyncWorker]'s run: boots the node and holds it until it is idle. */
    suspend fun syncRun() {
        hold {
            node.startIfStopped()
            untilIdle()
        }
    }

    /**
     * A push woke this device ([YapUnifiedPushService], and the play flavor's FCM service): something waits for it to
     * sync. An expedited [PushWakeWorker] is asked for, in place of one that hasn't started; a run that has starts its
     * timer again instead, so that a burst of wakes costs one boot. A wake is ignored while the app is on screen with
     * its node running; in the always-on mode it makes sure the node service runs, and what comes in until the
     * node is idle again is news.
     */
    fun onPushWake(): PushWakeHandling {
        if (mode == BackgroundMode.ALWAYS_ON) {
            platform.startNodeService()
            wakeWhileAlwaysOn()
            return PushWakeHandling.ALWAYS_ON
        }
        if (windowFocused.value && node.orchestrators.value?.state?.value == OrchestratorState.Running) {
            return PushWakeHandling.IGNORED
        }
        node.setWokenByPush(true)
        synchronized(lock) {
            restarts.value++
            serviceForWake()
            if (wakeRuns.count > 0) return PushWakeHandling.EXTENDED
            wakeAsked = true
            platform.scheduleWake()
            stopServiceIfWorkerIsOverdue(serviceWakes.value)
        }
        return PushWakeHandling.SCHEDULED
    }

    /** Now, while the push still lets the app start a service from the background. Under [lock]. */
    private fun serviceForWake() {
        wakeWantsService = true
        serviceWakes.value++
        platform.startNodeService()
    }

    /** Ends the service of [wake], unless another wake wants it since. */
    private fun endServiceFor(wake: Int) {
        synchronized(lock) {
            if (serviceWakes.value != wake) return
            wakeWantsService = false
            stopServiceUnlessWanted()
        }
    }

    /**
     * Ends each wake's service once something came after it, nothing more is on its way and nothing rings; the run goes
     * on without it until the node is idle. Runs until cancelled.
     */
    private suspend fun endServiceOnceFetched() {
        serviceWakes.collectLatest { wake ->
            val before = node.activity.first().lastPacketAt
            combine(node.activity, ringing) { now, call ->
                val packetAt = now.lastPacketAt.takeIf { it != before }
                packetAt?.takeUnless { now.syncing || now.delivering || call != null }
            }.distinctUntilChanged().mapLatest { packetAt ->
                if (packetAt != null) delay(times.settle)
                packetAt != null
            }.first { it }
            endServiceFor(wake)
        }
    }

    /** A worker that waits long, for a network or for quota, doesn't keep the service meanwhile. */
    private fun stopServiceIfWorkerIsOverdue(wake: Int) {
        scope.launch {
            delay(times.giveUp)
            // The worker counts as another wake once it runs.
            endServiceFor(wake)
        }
    }

    /** The node runs on after this wake's run, so the wake is taken back when a run of its own would have ended. */
    private fun wakeWhileAlwaysOn() {
        synchronized(lock) {
            restarts.value++
            node.setWokenByPush(true)
            if (alwaysOnWoken) return
            alwaysOnWoken = true
        }
        scope.launch {
            node.startIfStopped(wokenByPush = true)
            untilIdle {
                alwaysOnWoken = false
                node.setWokenByPush(false)
            }
        }
    }

    /**
     * [PushWakeWorker]'s run: boots the node and holds it until it is idle. Every run is a whole one, so one that
     * WorkManager starts late (it waited for a network) or again (it was stopped, or the process died) still syncs.
     */
    suspend fun wakeRun() {
        synchronized(lock) {
            wakeAsked = false
            // Again: this may be a new process, or a worker that came late.
            serviceForWake()
        }
        try {
            coroutineScope {
                val fetching = launch { endServiceOnceFetched() }
                countedRun(wakeRuns) {
                    // Said again: this may be a new process, or a node that stopped since the wake.
                    node.startIfStopped(wokenByPush = true)
                }
                fetching.cancel()
            }
        } finally {
            synchronized(lock) { if (!wakeAsked && wakeRuns.count == 0) wakeWantsService = false }
            stopServiceUnlessWanted()
        }
    }

    /**
     * [LingerWorker]'s run: holds the node until it is idle after the app left the screen or a call ended. Leaving the
     * app again meanwhile starts its timer again.
     */
    suspend fun linger() = countedRun(lingerRuns) {}

    /** A run that [runs] counts for as long as a restart still reaches its timer. */
    private suspend fun countedRun(runs: RunCount, begin: suspend () -> Unit) {
        synchronized(lock) { runs.count++ }
        var counted = true
        try {
            hold {
                begin()
                // Under the lock, so a restart either reaches this run's timer or asks for the next run.
                untilIdle {
                    runs.count--
                    counted = false
                }
            }
        } finally {
            if (counted) synchronized(lock) { runs.count-- }
        }
    }

    /**
     * Waits until [IdleTimer] has run out, and a call ringing here was answered or stopped ringing. [atEnd] runs under
     * [lock], at a moment when no restart is left uncounted.
     */
    private suspend fun untilIdle(atEnd: () -> Unit = {}) {
        val inputs = combine(node.activity, ringing.map { it != null }, restarts, ::IdleInputs).distinctUntilChanged()
        while (true) {
            val timer = IdleTimer(times, timeSource)
            val counted = inputs.transformLatest { now ->
                timer.update(now)
                delay(timer.left())
                emit(now.restarts)
            }.first()
            val ended = synchronized(lock) { (restarts.value == counted).also { if (it) atEnd() } }
            if (ended) return
        }
    }

    /** Whether [NodeService] has something to run for: the always-on mode, a call, or a push wake whose messages are not in. */
    fun serviceWanted(): Boolean =
        mode == BackgroundMode.ALWAYS_ON || calls.value != null || synchronized(lock) { wakeWantsService }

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
        // A call may be running the service already.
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
     * process alive for it; [nodeUnwanted] keeps the node. When it ends off screen, the node runs on until it is idle.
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

    /** Under the lock, so that it never stops the service a push wake just started. */
    private fun stopServiceUnlessWanted() {
        synchronized(lock) { if (!serviceWanted()) platform.stopNodeService() }
    }

    private fun lingerFromNow() {
        synchronized(lock) {
            restarts.value++
            if (lingerRuns.count == 0) platform.scheduleLinger()
        }
    }

    /**
     * Runs [block], then stops the node if no other hold is left, no call runs, the mode is not always on and the app
     * is off screen, all judged under the session's lifecycle lock, when the stop would run.
     */
    private suspend fun hold(block: suspend () -> Unit) {
        holds.incrementAndGet()
        try {
            block()
        } finally {
            if (holds.decrementAndGet() == 0) withContext(NonCancellable) { stopIfUnwanted() }
        }
    }

    private suspend fun stopIfUnwanted() {
        node.stopNode(::nodeUnwanted)
        synchronized(lock) {
            if (restartPending() && nodeUnwanted() && !wakeAsked) platform.endProcess()
        }
    }

    private fun nodeUnwanted(): Boolean =
        holds.get() == 0 && calls.value == null && mode != BackgroundMode.ALWAYS_ON && !windowFocused.value

    /** Read and changed under [lock]. */
    private class RunCount {
        var count = 0
    }
}
