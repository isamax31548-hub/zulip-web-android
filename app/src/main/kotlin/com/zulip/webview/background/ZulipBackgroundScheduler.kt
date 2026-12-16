package com.zulip.webview.background

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

object ZulipBackgroundScheduler {
    private const val PERIODIC_WORK_NAME = "zulip_web_periodic_poll"
    private const val ONE_TIME_WORK_NAME = "zulip_web_alarm_poll"
    private const val ALARM_REQUEST_CODE = 5201

    fun scheduleNext(context: Context) {
        val appContext = context.applicationContext
        val settings = BackgroundSyncPrefs.getSettings(appContext)
        val session = BackgroundSyncPrefs.getSession(appContext)
        if (!settings.enabled || session.serverUrl.isNullOrBlank()) {
            cancelAll(appContext)
            return
        }

        val networkType = if (settings.wifiOnly) {
            NetworkType.UNMETERED
        } else {
            NetworkType.CONNECTED
        }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .build()

        val periodicMinutes = when (settings.powerMode) {
            BackgroundSyncPrefs.MODE_ULTRA_SAVER -> 30L
            BackgroundSyncPrefs.MODE_CUSTOM -> settings.customIntervalMinutes.coerceAtLeast(15).toLong()
            else -> 15L
        }

        val periodicWork = PeriodicWorkRequestBuilder<ZulipPollWorker>(
            periodicMinutes,
            TimeUnit.MINUTES,
            5,
            TimeUnit.MINUTES,
        )
            .setConstraints(constraints)
            .build()

        try {
            WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                periodicWork,
            )
        } catch (_: Throwable) {
        }

        val status = BackgroundSyncPrefs.getStatus(appContext)
        if (status.isAppInForeground) {
            cancelAlarmOnly(appContext)
            return
        }

        val pm = appContext.getSystemService(PowerManager::class.java)
        val isInteractive = pm?.isInteractive ?: false
        val isPowerSave = pm?.isPowerSaveMode ?: false
        val hasActiveNotifications = if (session.userId > 0) {
            NativeNotificationRenderer(appContext).hasActiveNotificationsForAccount(
                session.serverUrl,
                session.userId,
            )
        } else {
            false
        }

        val delayMinutes = BackgroundSyncPrefs.computeNextAlarmDelayMinutes(
            powerMode = settings.powerMode,
            customIntervalMinutes = settings.customIntervalMinutes,
            isInteractive = isInteractive,
            isPowerSaveMode = isPowerSave,
            consecutiveIdleChecks = status.consecutiveIdleChecks,
            hasActiveNotifications = hasActiveNotifications,
        )

        if (delayMinutes == null) {
            cancelAlarmOnly(appContext)
            return
        }

        try {
            val alarmManager = appContext.getSystemService(AlarmManager::class.java) ?: return
            val triggerAt = SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(delayMinutes.toLong())
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAt,
                alarmPendingIntent(appContext),
            )
        } catch (_: Throwable) {
        }
    }

    fun enqueueImmediateOneTimePoll(context: Context) {
        val appContext = context.applicationContext
        val settings = BackgroundSyncPrefs.getSettings(appContext)
        val session = BackgroundSyncPrefs.getSession(appContext)
        if (!settings.enabled || session.serverUrl.isNullOrBlank()) {
            cancelAll(appContext)
            return
        }

        val networkType = if (settings.wifiOnly) {
            NetworkType.UNMETERED
        } else {
            NetworkType.CONNECTED
        }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .build()

        val request = OneTimeWorkRequestBuilder<ZulipPollWorker>()
            .setConstraints(constraints)
            .build()

        try {
            WorkManager.getInstance(appContext).enqueueUniqueWork(
                ONE_TIME_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request,
            )
        } catch (_: Throwable) {
        }
    }

    fun cancelAlarmOnly(context: Context) {
        val appContext = context.applicationContext
        try {
            val alarmManager = appContext.getSystemService(AlarmManager::class.java) ?: return
            alarmManager.cancel(alarmPendingIntent(appContext))
        } catch (_: Throwable) {
        }
    }

    fun cancelAll(context: Context) {
        val appContext = context.applicationContext
        cancelAlarmOnly(appContext)
        try {
            val wm = WorkManager.getInstance(appContext)
            wm.cancelUniqueWork(PERIODIC_WORK_NAME)
            wm.cancelUniqueWork(ONE_TIME_WORK_NAME)
        } catch (_: Throwable) {
        }
    }

    private fun alarmPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, PollAlarmReceiver::class.java)
        return PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
