package com.takeabreak.controller

import android.content.Context
import android.util.Log
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.TextStyle
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Sends a once-a-week SMS summarizing the past 7 full days (average screen time per day and
 * top 5 apps used) at the configured day of week and local time (default Sunday 9:00 AM),
 * then reschedules itself for the following week.
 */
class WeeklySummaryWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        val app = applicationContext
        if (!Prefs.isWeeklySummaryEnabled(app) || !Prefs.isValidPhoneNumber(Prefs.getSmsPhoneNumber(app))) {
            cancel(app)
            return Result.success()
        }

        val today = LocalDate.now()
        val todayKey = UsageHistoryCodec.formatDateKey(today)
        if (Prefs.getLastWeeklySummaryDate(app) != todayKey) {
            Prefs.setLastWeeklySummaryDate(app, todayKey)
            UsageHistoryStore.checkpointToday(app)
            val history = UsageHistoryStore.loadWithLiveToday(app)
            val excluded = AppList.excludedLauncherAndImePackages(app)
            // Summarize the 7 completed days ending yesterday (e.g. Sun–Sat on Sunday 9 AM).
            val summary = UsageHistoryCodec.buildWeeklySummary(
                data = history,
                endDate = today.minusDays(1),
                windowDays = 7,
                excludedPackages = excluded,
            )
            val pm = app.packageManager
            val msg = UsageHistoryCodec.formatWeeklySummarySms(summary) { pkg ->
                try {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                } catch (_: Exception) {
                    pkg
                }
            }
            PeerLink.reportWeeklySummary(app, msg)
        } else {
            Log.i(TAG, "Weekly summary already sent for $todayKey; skipping duplicate")
        }

        syncSchedule(app)
        return Result.success()
    }

    companion object {
        private const val TAG = "TakeABreak"
        private const val WORK_NAME = "weekly_summary_sms"

        fun syncSchedule(context: Context) {
            val app = context.applicationContext
            if (!Prefs.isWeeklySummaryEnabled(app) || !Prefs.isValidPhoneNumber(Prefs.getSmsPhoneNumber(app))) {
                cancel(app)
                return
            }

            val dayOfWeek = DayOfWeek.of(Prefs.getWeeklySummaryDayOfWeek(app))
            val hour = Prefs.getWeeklySummaryHour(app)
            val minute = Prefs.getWeeklySummaryMinute(app)
            val alreadySentToday = Prefs.getLastWeeklySummaryDate(app) == Prefs.currentDateKey()
            val delayMs = computeNextDelayMs(
                now = LocalDateTime.now(),
                targetDay = dayOfWeek,
                hour = hour,
                minute = minute,
                alreadySentToday = alreadySentToday,
            )

            val request = OneTimeWorkRequestBuilder<WeeklySummaryWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .build()
            WorkManager.getInstance(app).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )
            Log.i(
                TAG,
                "Scheduled weekly summary for %s %02d:%02d (in %d min)".format(
                    dayName(dayOfWeek),
                    hour,
                    minute,
                    delayMs / 60_000L,
                ),
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
        }

        /** Pure calculation for next scheduled weekly run delay in milliseconds (unit-testable). */
        fun computeNextDelayMs(
            now: LocalDateTime,
            targetDay: DayOfWeek,
            hour: Int,
            minute: Int,
            alreadySentToday: Boolean,
        ): Long {
            val targetTime = LocalTime.of(hour.coerceIn(0, 23), minute.coerceIn(0, 59))
            var daysAhead = (targetDay.value - now.dayOfWeek.value + 7) % 7
            var candidate = LocalDateTime.of(now.toLocalDate().plusDays(daysAhead.toLong()), targetTime)
            if ((daysAhead == 0) && (alreadySentToday || !candidate.isAfter(now))) {
                candidate = candidate.plusWeeks(1)
            }
            return Duration.between(now, candidate).toMillis().coerceAtLeast(60_000L)
        }

        fun dayName(day: DayOfWeek): String =
            day.getDisplayName(TextStyle.FULL, Locale.getDefault())
    }
}
