package org.yapyap

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.yapyap.gui.prefs.BackgroundMode
import org.yapyap.gui.session.ActiveCall
import org.yapyap.gui.session.YapSession
import org.yapyap.orchestrator.OrchestratorState
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/** How long the node stays up after the app leaves the screen, so that a quick switch away costs no restart. */
private val LINGER = 1.minutes

/**
 * How long a periodic run keeps the node up: boot, Tor, then pulling what arrived while it was stopped (5 s on the
 * emulator with Tor's state cached), well inside the 5-minute timeout JobScheduler gave each run.
 */
private val SYNC_WINDOW = 3.minutes

private const val SYNC_WORK = "sync"
private const val LINGER_WORK = "linger"

/**
 * Runs the node in the background as the user's [BackgroundMode] says.
 *
 * - **Always on:** [NodeService] runs while the node does: started when the node is Running, or when the app leaves
 *   the screen while it boots, and stopped when it settles anywhere else, so a device without an account never shows
 *   it.
 * - **Periodic:** no service. The node runs while the app is on screen and for [LINGER] after it leaves, then stops;
 *   [SyncWorker] boots it, with a network, for [SYNC_WINDOW] every 15 minutes at best (JobScheduler may hold a run
 *   up to 31 minutes more to batch it, Doze longer). Android freezes a process that has nothing on screen and no
 *   running work, so the linger runs in a worker too ([LingerWorker]); the node stops when the last of these holds
 *   ends while the app is off screen. A call runs [NodeService] and holds the node until it ends; the node then
 *   lingers as after the app leaves the screen.
 *
 * In either mode [NodeService] follows the call itself, recording through it.
 */
class BackgroundRunner(
    private val context: Context,
    private val session: YapSession,
    private val calls: StateFlow<ActiveCall?>,
) {
    private val workManager get() = WorkManager.getInstance(context)
    private val holds = AtomicInteger()

    @Volatile
    private var lingerUntil = TimeSource.Monotonic.markNow()

    fun start() {
        session.scope.launch {
            session.prefsController.prefs.map { it.notifications.background }.distinctUntilChanged()
                .collectLatest { mode ->
                    when (mode) {
                        BackgroundMode.ALWAYS_ON -> keepServiceWithNode()
                        BackgroundMode.PERIODIC -> runWhileOnScreen()
                    }
                }
        }
    }

    /** [SyncWorker]'s run: boots the node and holds it for [SYNC_WINDOW]. */
    suspend fun syncWindow() {
        hold {
            startNode()
            delay(SYNC_WINDOW)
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

    private suspend fun keepServiceWithNode() {
        workManager.cancelUniqueWork(SYNC_WORK)
        workManager.cancelUniqueWork(LINGER_WORK)
        // The first value is where the app already is, not a move.
        val appLeaves = session.windowFocused.drop(1).filter { onScreen -> !onScreen }
        session.orchestratorFlow.filterNotNull().collectLatest { orchestrator ->
            // One collector judging by the state as it runs, so a leave never undoes a later settle.
            merge(orchestrator.state.map { false }, appLeaves.map { true }).collect { appLeft ->
                when (orchestrator.state.value) {
                    OrchestratorState.Running -> if (!appLeft) NodeService.start(context)

                    // Android 12+ refuses to start the service from the background without the battery exemption,
                    // but still allows it just after the app leaves the screen, so a boot the app leaves gets it then.
                    OrchestratorState.Created, OrchestratorState.Starting -> if (appLeft) NodeService.start(context)

                    OrchestratorState.SetupRequired, is OrchestratorState.ResetRequired,
                    is OrchestratorState.Failed, OrchestratorState.Stopped,
                        -> NodeService.stop(context)

                    OrchestratorState.Stopping -> Unit
                }
            }
        }
    }

    private suspend fun runWhileOnScreen(): Unit = coroutineScope {
        NodeService.stop(context)
        val every = PeriodicWorkRequest.MIN_PERIODIC_INTERVAL_MILLIS
        val sync = PeriodicWorkRequestBuilder<SyncWorker>(every, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        workManager.enqueueUniquePeriodicWork(SYNC_WORK, ExistingPeriodicWorkPolicy.KEEP, sync)
        launch { serviceThroughCalls() }
        var wasOnScreen = session.windowFocused.value
        session.windowFocused.collect { onScreen ->
            if (onScreen) {
                startNode()
            } else if (wasOnScreen) {
                lingerFromNow()
            }
            wasOnScreen = onScreen
        }
    }

    /**
     * The periodic mode's calls: one runs [NodeService] (started on screen, where calls are joined), which keeps the
     * process alive for it; [nodeUnwanted] keeps the node. When it ends off screen, the node lingers.
     */
    private suspend fun serviceThroughCalls() {
        var wasInCall = false
        calls.map { it != null }.distinctUntilChanged().collect { inCall ->
            if (inCall) {
                NodeService.start(context)
            } else if (wasInCall) {
                NodeService.stop(context)
                if (!session.windowFocused.value) lingerFromNow()
            }
            wasInCall = inCall
        }
    }

    private fun lingerFromNow() {
        lingerUntil = TimeSource.Monotonic.markNow() + LINGER
        // A linger already queued or running waits for the new deadline.
        workManager.enqueueUniqueWork(LINGER_WORK, ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<LingerWorker>().build())
    }

    /**
     * Runs [block], then stops the node if no other hold is left, no call runs, the mode is still periodic and the app
     * is off screen, all judged under the session's lifecycle lock, when the stop would run.
     */
    private suspend fun hold(block: suspend () -> Unit) {
        holds.incrementAndGet()
        try {
            block()
        } finally {
            if (holds.decrementAndGet() == 0) withContext(NonCancellable) { session.stopNode(::nodeUnwanted) }
        }
    }

    private fun nodeUnwanted(): Boolean =
        holds.get() == 0 &&
            calls.value == null &&
            session.prefsController.prefs.value.notifications.background == BackgroundMode.PERIODIC &&
            !session.windowFocused.value

    /**
     * Boots the node unless it is up or on its way; a node still stopping boots again once it has stopped. On the
     * main thread, like every other caller of [YapSession.start].
     */
    private suspend fun startNode() {
        withContext(Dispatchers.Main) { session.startIfStopped() }
    }
}
