package com.takeabreak.controller

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Receives system wall-clock ([Intent.ACTION_TIME_CHANGED]) and time-zone
 * ([Intent.ACTION_TIMEZONE_CHANGED]) broadcasts to detect limit-bypass time manipulation
 * and keep daily/weekly scheduled SMS workers aligned.
 */
class TimeChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if ((action != Intent.ACTION_TIME_CHANGED) && (action != Intent.ACTION_TIMEZONE_CHANGED)) {
            return
        }
        val reason = if (action == Intent.ACTION_TIME_CHANGED) "time_set" else "timezone_changed"
        TimeChangeMonitor.check(context, reason)
        DailyStatusWorker.syncSchedule(context)
        WeeklySummaryWorker.syncSchedule(context)
    }
}
