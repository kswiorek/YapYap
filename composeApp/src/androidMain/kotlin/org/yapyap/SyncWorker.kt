package org.yapyap

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/** The periodic background mode's sync run ([BackgroundRunner.syncWindow]). */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        (applicationContext as YapYapApplication).background.syncWindow()
        return Result.success()
    }
}
