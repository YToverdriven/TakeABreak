package com.takeabreak.controller

import android.app.Application

class TakeABreakApp : Application() {
    override fun onCreate() {
        super.onCreate()
        TimeChangeMonitor.check(this, "app_start")
        PeerLink.ensureScheduled(this)
        DailyStatusWorker.syncSchedule(this)
        WeeklySummaryWorker.syncSchedule(this)
        SmsAlerts.processQueue(this)
    }
}
