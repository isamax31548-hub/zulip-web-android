package com.zulip.webview.updater

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.zulip.webview.background.BackgroundSyncPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class AppUpdateCheckWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        AppUpdater.maybeRunBackgroundCheck(applicationContext)
        Result.success()
    }
}

object AppUpdateScheduler {
    const val DAILY_UPDATE_WORK_NAME = "zulip_web_daily_update_check"

    fun syncSchedule(context: Context) {
        val appContext = context.applicationContext
        AppUpdater.getValidPendingRelease(appContext)
        val prefs = BackgroundSyncPrefs.getUpdatePrefs(appContext)
        if (!prefs.autoCheckEnabled) {
            try {
                WorkManager.getInstance(appContext).cancelUniqueWork(DAILY_UPDATE_WORK_NAME)
            } catch (_: Throwable) {
            }
            AppUpdater.cancelUpdateNotification(appContext)
            return
        }

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val dailyWork = PeriodicWorkRequestBuilder<AppUpdateCheckWorker>(
            15,
            TimeUnit.MINUTES,
            5,
            TimeUnit.MINUTES,
        )
            .setConstraints(constraints)
            .build()

        try {
            WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
                DAILY_UPDATE_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                dailyWork,
            )
        } catch (_: Throwable) {
        }
    }
}
