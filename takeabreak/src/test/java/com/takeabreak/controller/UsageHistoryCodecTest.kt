package com.takeabreak.controller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class UsageHistoryCodecTest {

    @Test
    fun gzipRoundTripAndCompactSizeForFullYear() {
        val today = LocalDate.of(2026, 12, 3)
        val days = LinkedHashMap<String, Map<String, Long>>()
        val samplePkgs = (0 until 15).map { "com.example.app$it" }
        for (offset in 0 until 365) {
            val date = today.minusDays(offset.toLong())
            val map = LinkedHashMap<String, Long>()
            for ((idx, pkg) in samplePkgs.withIndex()) {
                map[pkg] = ((idx + 1) * 180L) + (offset % 60)
            }
            days[UsageHistoryCodec.formatDateKey(date)] = map
        }

        val input = UsageHistoryCodec.HistoryData(
            firstTrackedDate = UsageHistoryCodec.formatDateKey(today.minusDays(364)),
            days = days,
        )
        val encoded = UsageHistoryCodec.encodeGzip(input, referenceToday = today)
        // Full year of 15 apps/day should stay well under 25 KB compressed.
        assertTrue("Expected compact gzip < 25KB, was ${encoded.size} bytes", encoded.size < 25_000)

        val decoded = UsageHistoryCodec.decodeGzip(encoded)
        assertEquals(input.firstTrackedDate, decoded.firstTrackedDate)
        assertEquals(365, decoded.days.size)
        assertEquals(
            days[UsageHistoryCodec.formatDateKey(today)],
            decoded.days[UsageHistoryCodec.formatDateKey(today)],
        )
    }

    @Test
    fun pruneDropsEntriesOlderThanRetention() {
        val today = LocalDate.of(2026, 12, 3)
        val oldKey = UsageHistoryCodec.formatDateKey(today.minusDays(400))
        val recentKey = UsageHistoryCodec.formatDateKey(today.minusDays(10))
        val data = UsageHistoryCodec.HistoryData(
            firstTrackedDate = oldKey,
            days = mapOf(
                oldKey to mapOf("com.app.old" to 100L),
                recentKey to mapOf("com.app.new" to 200L),
            ),
        )
        val pruned = UsageHistoryCodec.pruneOldDays(data, referenceToday = today)
        assertEquals(1, pruned.days.size)
        assertTrue(pruned.days.containsKey(recentKey))
    }

    @Test
    fun weeklySummaryComputesAverageTopFiveAndExcludesSelf() {
        val endDate = LocalDate.of(2026, 12, 5) // Saturday
        val data = UsageHistoryCodec.HistoryData(
            firstTrackedDate = "20261101", // > 7 days ago -> full 7-day denominator
            days = mapOf(
                "20261129" to mapOf(
                    "com.yt" to 3600L,
                    "com.browser" to 1800L,
                    "com.takeabreak.controller" to 900L,
                ),
                "20261201" to mapOf(
                    "com.yt" to 3600L,
                    "com.chat" to 1200L,
                    "com.maps" to 600L,
                    "com.music" to 300L,
                    "com.notes" to 120L,
                    "com.sixth" to 60L,
                ),
            ),
        )

        val summary = UsageHistoryCodec.buildWeeklySummary(
            data = data,
            endDate = endDate,
            windowDays = 7,
            excludedPackages = setOf("com.launcher"),
        )
        // Total excludes com.takeabreak.controller: 3600+1800 + 3600+1200+600+300+120+60 = 11280s
        assertEquals(11280L, summary.totalSec)
        assertEquals(7, summary.trackedDaysCount)
        assertEquals(11280L / 7L, summary.avgPerDaySec)
        assertEquals(5, summary.topFiveApps.size)
        assertEquals("com.yt" to 7200L, summary.topFiveApps[0])
        assertEquals("com.browser" to 1800L, summary.topFiveApps[1])
        assertEquals("com.chat" to 1200L, summary.topFiveApps[2])
        assertEquals("com.maps" to 600L, summary.topFiveApps[3])
        assertEquals("com.music" to 300L, summary.topFiveApps[4])

        val sms = UsageHistoryCodec.formatWeeklySummarySms(summary) { pkg -> pkg.removePrefix("com.") }
        assertTrue(sms.contains("Take a Break weekly summary (Nov 29 - Dec 5)"))
        assertTrue(sms.contains("Avg 27m/day"))
        assertTrue(sms.contains("1. yt (2h)"))
        assertTrue(sms.contains("5. music (5m)"))
    }

    @Test
    fun weeklySummaryUsesPartialDenominatorForNewInstall() {
        val endDate = LocalDate.of(2026, 12, 3)
        val data = UsageHistoryCodec.HistoryData(
            firstTrackedDate = "20261201", // 3 days tracked: Dec 1, 2, 3
            days = mapOf(
                "20261201" to mapOf("com.a" to 3600L),
                "20261203" to mapOf("com.a" to 1800L),
            ),
        )
        val summary = UsageHistoryCodec.buildWeeklySummary(data, endDate)
        assertEquals(3, summary.trackedDaysCount)
        assertEquals(1800L, summary.avgPerDaySec)
    }

    @Test
    fun csvEscapesCommasAndQuotes() {
        val data = UsageHistoryCodec.HistoryData(
            firstTrackedDate = "20261203",
            days = mapOf("20261203" to mapOf("com.test" to 95L)),
        )
        val csv = UsageHistoryCodec.formatCsv(data, emptySet()) { "App, \"Quoted\"" }
        assertTrue(csv.contains("date,app_name,package_name,seconds,formatted"))
        assertTrue(csv.contains("2026-12-03,\"App, \"\"Quoted\"\"\",com.test,95,1 min 35 sec"))
    }
}
