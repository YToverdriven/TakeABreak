package com.takeabreak.controller

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDateTime

class WeeklySummaryWorkerTest {

    @Test
    fun schedulesSameDayWhenBeforeTargetTime() {
        // Sunday Dec 6, 2026 at 08:00 -> target Sunday 09:00 -> 1 hour away
        val now = LocalDateTime.of(2026, 12, 6, 8, 0)
        val delay = WeeklySummaryWorker.computeNextDelayMs(
            now = now,
            targetDay = DayOfWeek.SUNDAY,
            hour = 9,
            minute = 0,
            alreadySentToday = false,
        )
        assertEquals(60 * 60_000L, delay)
    }

    @Test
    fun schedulesNextWeekWhenAlreadyPassedOrAlreadySentToday() {
        val nowAfter = LocalDateTime.of(2026, 12, 6, 9, 30)
        val delayAfter = WeeklySummaryWorker.computeNextDelayMs(
            now = nowAfter,
            targetDay = DayOfWeek.SUNDAY,
            hour = 9,
            minute = 0,
            alreadySentToday = false,
        )
        assertEquals(((7 * 24 * 60) - 30) * 60_000L, delayAfter)

        val nowBefore = LocalDateTime.of(2026, 12, 6, 8, 0)
        val delaySent = WeeklySummaryWorker.computeNextDelayMs(
            now = nowBefore,
            targetDay = DayOfWeek.SUNDAY,
            hour = 9,
            minute = 0,
            alreadySentToday = true,
        )
        assertEquals(((7 * 24) + 1) * 60 * 60_000L, delaySent)
    }

    @Test
    fun schedulesAcrossMidweekToSunday() {
        // Thursday Dec 3, 2026 at 09:00 -> Sunday Dec 6, 2026 at 09:00 -> exactly 3 days
        val now = LocalDateTime.of(2026, 12, 3, 9, 0)
        val delay = WeeklySummaryWorker.computeNextDelayMs(
            now = now,
            targetDay = DayOfWeek.SUNDAY,
            hour = 9,
            minute = 0,
            alreadySentToday = false,
        )
        assertEquals(3L * 24 * 60 * 60_000L, delay)
    }
}
