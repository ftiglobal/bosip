package com.babytracker.milk.data

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import java.time.LocalDate

class BackgroundSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val settings = SyncSettings(applicationContext)
        if (!settings.configured) {
            SyncPollScheduler.stop(applicationContext)
            return Result.success()
        }
        SyncPollScheduler.ensureRunning(applicationContext)
        return try {
            SheetSync(AppDatabase.get(applicationContext), settings).sync(LocalDate.now())
            ReminderScheduler.syncAllFromDb(applicationContext)
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}
