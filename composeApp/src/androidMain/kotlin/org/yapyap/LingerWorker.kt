package org.yapyap

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/** The periodic background mode's hold after the app leaves the screen ([BackgroundRunner.linger]). */
class LingerWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        (applicationContext as YapYapApplication).background.linger()
        return Result.success()
    }
}
