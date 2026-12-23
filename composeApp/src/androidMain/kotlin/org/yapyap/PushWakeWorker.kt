package org.yapyap

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/**
 * A push wake's run ([BackgroundRunner.wakeRun]). WorkManager runs it again if it was stopped or the process died, and
 * a run again is a whole one.
 */
class PushWakeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        (applicationContext as YapYapApplication).background.wakeRun()
        return Result.success()
    }
}
