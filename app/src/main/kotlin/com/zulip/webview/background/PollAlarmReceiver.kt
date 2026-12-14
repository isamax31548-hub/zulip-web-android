package com.zulip.webview.background

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class PollAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val appContext = context.applicationContext
        val status = BackgroundSyncPrefs.getStatus(appContext)
        if (!status.isAppInForeground) {
            ZulipBackgroundScheduler.enqueueImmediateOneTimePoll(appContext)
        }
        ZulipBackgroundScheduler.scheduleNext(appContext)
    }
}
