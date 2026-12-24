package org.yapyap

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

private const val SYNC_WORK = "sync"
private const val LINGER_WORK = "linger"
private const val WAKE_WORK = "wake"
private const val TAG = "YapYapPush"

/**
 * [BackgroundRunner]'s platform: [NodeService], WorkManager, and the process. [beforeEnd] runs just before
 * [endProcess] ends the process (the preferences' pending write).
 */
class AndroidBackgroundPlatform(private val context: Context, private val beforeEnd: () -> Unit) : BackgroundPlatform {
    private val workManager get() = WorkManager.getInstance(context)

    override fun startNodeService() = NodeService.start(context)

    override fun stopNodeService() {
        NodeService.stop(context)
    }

    /**
     * Every 15 minutes at best: JobScheduler may hold a run up to 31 minutes more to batch it, Doze longer. The push
     * mode keeps the same cadence as its fallback; what a longer one would save is to be measured on real phones
     * (docs/modules/mobile/push-notifications.md, Real-phone matrix).
     */
    override fun schedulePeriodicSync() {
        val every = PeriodicWorkRequest.MIN_PERIODIC_INTERVAL_MILLIS
        val sync = PeriodicWorkRequestBuilder<SyncWorker>(every, TimeUnit.MILLISECONDS)
            .setConstraints(withNetwork())
            .build()
        workManager.enqueueUniquePeriodicWork(SYNC_WORK, ExistingPeriodicWorkPolicy.KEEP, sync)
    }

    override fun cancelPeriodicSync() {
        workManager.cancelUniqueWork(SYNC_WORK)
    }

    /** Replacing is safe as in [scheduleWake]. */
    override fun scheduleLinger() {
        val linger = OneTimeWorkRequestBuilder<LingerWorker>().build()
        workManager.enqueueUniqueWork(LINGER_WORK, ExistingWorkPolicy.REPLACE, linger)
    }

    override fun cancelLinger() {
        workManager.cancelUniqueWork(LINGER_WORK)
    }

    /**
     * Replacing is safe for a run too: the runner asks only when none has its timer running, so one still going is
     * either stopping the node, which nothing cuts short, or only just starting, and the new one starts over. Out of the expedited quota it runs as ordinary work, later. The network constraint is
     * what lifts Doze's network block for the job (`frontend/background-work.md`).
     */
    override fun scheduleWake() {
        val wake = OneTimeWorkRequestBuilder<PushWakeWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(withNetwork())
            .build()
        workManager.enqueueUniqueWork(WAKE_WORK, ExistingWorkPolicy.REPLACE, wake)
    }

    /**
     * A visible activity (the app's own, or the QR scanner over it) keeps the process; the next idle moment ends it.
     * A foreground service doesn't: the runner asks only once the node has stopped and nothing needs the service.
     */
    override fun endProcess() {
        val state = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(state)
        val shown = state.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
            state.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
        if (shown) return
        beforeEnd()
        Log.i(TAG, "Ending the idle process, so that its next start initializes the new Firebase project")
        Process.killProcess(Process.myPid())
    }

    private fun withNetwork(): Constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
}
