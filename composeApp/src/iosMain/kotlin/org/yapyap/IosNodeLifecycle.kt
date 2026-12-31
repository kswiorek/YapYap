@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.gui.session.ActiveCall
import org.yapyap.gui.session.IosNotifications
import org.yapyap.gui.session.IosShares
import org.yapyap.gui.session.YapSession
import platform.BackgroundTasks.BGAppRefreshTaskRequest
import platform.BackgroundTasks.BGTask
import platform.BackgroundTasks.BGTaskScheduler
import platform.Foundation.NSDate
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNotificationName
import platform.Foundation.NSOperationQueue
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIApplicationWillResignActiveNotification
import platform.UIKit.UIBackgroundTaskInvalid
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

/** Also in the app's Info.plist, which lists the background tasks it may ask for. */
private const val REFRESH_TASK = "org.yapyap.refresh"

/**
 * How long the node runs off screen. iOS allows about 30 seconds in both cases, and stopping the node takes some of it.
 *
 * @property linger at most, after the app leaves the screen or a call ends off it.
 * @property refresh at most, in a background refresh, Tor's start included.
 * @property settle without anything to send or fetch, after which the node stops earlier.
 * @property refreshEvery the soonest iOS is asked for the next refresh; it decides itself when, and whether.
 */
data class IosBackgroundTimes(
    val linger: Duration = 15.seconds,
    val refresh: Duration = 20.seconds,
    val settle: Duration = 3.seconds,
    val refreshEvery: Duration = 15.minutes,
) {
    init {
        require(settle > Duration.ZERO) { "settle must be > 0" }
        require(linger > settle && refresh > settle) { "a run must outlast settle" }
    }
}

/**
 * Runs the node as iOS allows (docs/greenfield/ios.md): while the app is on screen, for a moment after it leaves, so
 * that what was just sent goes out, for as long as this device is in a call, whose sound iOS lets run on, and in the
 * short refreshes iOS grants now and then. Off screen iOS suspends the process otherwise, which cuts the node's
 * connections, so the node is stopped before.
 *
 * Everything here runs on the main thread, where iOS reports the app's moves.
 */
class IosNodeLifecycle(
    private val session: YapSession,
    private val call: StateFlow<ActiveCall?>,
    private val times: IosBackgroundTimes = IosBackgroundTimes(),
) {
    private val scope = CoroutineScope(session.scope.coroutineContext + Dispatchers.Main)

    /** What wants the node: the app on screen, a call, and each run off screen. The stop reads it on the session's own thread. */
    private val holds = MutableStateFlow(0)
    private var onScreen = false

    /** Call it once, before the app has finished launching. */
    fun start() {
        BGTaskScheduler.sharedScheduler.registerForTaskWithIdentifier(REFRESH_TASK, usingQueue = null) { task ->
            if (task != null) scope.launch { refresh(task) }
        }
        observe(UIApplicationWillEnterForegroundNotification) { enterScreen() }
        observe(UIApplicationDidBecomeActiveNotification) {
            // A launch reports no move to the foreground, only that the app became active.
            enterScreen()
            session.setWindowFocused(true)
            IosNotifications.askOnce()
            IosShares.receive(session)
        }
        observe(UIApplicationWillResignActiveNotification) { session.setWindowFocused(false) }
        observe(UIApplicationDidEnterBackgroundNotification) { leaveScreen() }
        scope.launch {
            call.map { it != null }.distinctUntilChanged().dropWhile { !it }.collect { inCall ->
                if (inCall) holds.update { it + 1 } else lingerThenRelease()
            }
        }
    }

    private fun enterScreen() {
        if (onScreen) return
        onScreen = true
        holds.update { it + 1 }
        session.startIfStopped()
    }

    private fun leaveScreen() {
        if (!onScreen) return
        onScreen = false
        requestRefresh()
        lingerThenRelease()
    }

    /** Lets go of the node once what waits to be sent is out, or [IosBackgroundTimes.linger] is over. */
    private fun lingerThenRelease() {
        val application = UIApplication.sharedApplication
        var task = UIBackgroundTaskInvalid
        val end = {
            if (task != UIBackgroundTaskInvalid) {
                application.endBackgroundTask(task)
                task = UIBackgroundTaskInvalid
            }
        }
        // iOS ends the app if the task is still open when its time is up.
        task = application.beginBackgroundTaskWithName("Finish sending", expirationHandler = end)
        scope.launch {
            try {
                untilSettled(times.linger, waitForLink = false)
            } finally {
                releaseNode()
                end()
            }
        }
    }

    /** One background refresh: the node starts, fetches what it can and stops again. */
    private suspend fun refresh(task: BGTask) {
        requestRefresh()
        holds.update { it + 1 }
        val run: Job = scope.launch {
            try {
                session.startIfStopped()
                untilSettled(times.refresh, waitForLink = true)
            } finally {
                releaseNode()
            }
        }
        task.expirationHandler = { run.cancel() }
        run.join()
        task.setTaskCompletedWithSuccess(!run.isCancelled)
    }

    /**
     * Returns once the node has had nothing to send or fetch for [IosBackgroundTimes.settle], or after [limit].
     * With [waitForLink] a node that has not reached anybody yet is not settled.
     */
    @OptIn(FlowPreview::class)
    private suspend fun untilSettled(limit: Duration, waitForLink: Boolean) {
        withTimeoutOrNull(limit) {
            activityOf(session.orchestratorFlow)
                .dropWhile { waitForLink && !it.linked }
                .debounce(times.settle)
                .first { !it.syncing && !it.delivering }
        }
    }

    /** Lets go of the node, which stops unless something else holds it by the time it would. */
    private suspend fun releaseNode() = withContext(NonCancellable) {
        holds.update { it - 1 }
        session.stopNode { holds.value == 0 }
    }

    private fun requestRefresh() {
        val request = BGAppRefreshTaskRequest(REFRESH_TASK)
        request.earliestBeginDate =
            NSDate.dateWithTimeIntervalSinceNow(times.refreshEvery.toDouble(DurationUnit.SECONDS))
        // Refused when the user has turned background refresh off: messages then come when the app opens.
        BGTaskScheduler.sharedScheduler.submitTaskRequest(request, error = null)
    }

    private fun observe(name: NSNotificationName, block: () -> Unit) {
        NSNotificationCenter.defaultCenter.addObserverForName(name, `object` = null, NSOperationQueue.mainQueue) {
            block()
        }
    }
}
