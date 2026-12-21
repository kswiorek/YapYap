package org.yapyap

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/**
 * A push wake's hold when Android refused [NodeService] a start from the background ([BackgroundRunner.wakeWindow]).
 * WorkManager runs it again if it was stopped or the process died, and a run again holds a whole window.
 */
class PushWakeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        (applicationContext as YapYapApplication).background.wakeWindow()
        return Result.success()
    }
}
