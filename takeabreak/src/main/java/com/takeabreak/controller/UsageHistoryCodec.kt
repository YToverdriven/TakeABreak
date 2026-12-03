package com.takeabreak.controller

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Pure serialization, summarization, and export logic for compact daily app usage history.
 *
 * Storage format (UTF-8 inside GZIP):
 *   Line 1: V1
 *   Line 2: F\t<YYYYMMDD>                  (earliest recorded date; may be empty)
 *   Line 3: P\t<pkg0>\t<pkg1>\t...        (deduplicated package name dictionary)
 *   Lines+: <YYYYMMDD>\t<idx>:<sec>,<idx>:<sec>,...
 *
 * Package names are stored only once in the dictionary and referenced by integer index,
 * keeping a full year of per-app daily usage to just a few kilobytes after GZIP compression.
 */
object UsageHistoryCodec {
    const val MAX_RETENTION_DAYS = 365
    val DATE_KEY_FORMAT: DateTimeFormatter = DateTimeFormatter.BASIC_ISO_DATE
    private val ISO_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE
    private val SHORT_MONTH_DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.US)
    private val SHORT_DAY_LABEL: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)

    data class HistoryData(
        val firstTrackedDate: String?,
        /** Map of YYYYMMDD -> (packageName -> whole seconds). */
        val days: Map<String, Map<String, Long>>,
    )

    data class WeeklySummary(
        val startDate: LocalDate,
        val endDate: LocalDate,
        /** Ordered oldest -> newest (always 7 entries for a 7-day window). */
        val dailyTotalsSec: List<Pair<LocalDate, Long>>,
        val totalSec: Long,
        val trackedDaysCount: Int,
        val avgPerDaySec: Long,
        /** All apps with usage > 0 in this window, sorted descending by seconds. */
        val appTotalsSec: List<Pair<String, Long>>,
    ) {
        val topFiveApps: List<Pair<String, Long>>
            get() = appTotalsSec.take(5)
    }

    fun parseDateKey(key: String): LocalDate? = try {
        LocalDate.parse(key, DATE_KEY_FORMAT)
    } catch (_: Exception) {
        null
    }

    fun formatDateKey(date: LocalDate): String = date.format(DATE_KEY_FORMAT)

    fun encodeGzip(data: HistoryData, referenceToday: LocalDate = LocalDate.now()): ByteArray {
        val pruned = pruneOldDays(data, referenceToday)
        val packages = LinkedHashMap<String, Int>()
        for ((_, appMap) in pruned.days) {
            for ((pkg, sec) in appMap) {
                if (sec <= 0L) continue
                val cleanPkg = sanitizeToken(pkg)
                if (cleanPkg.isNotEmpty() && !packages.containsKey(cleanPkg)) {
                    packages[cleanPkg] = packages.size
                }
            }
        }

        val sb = StringBuilder()
        sb.append("V1\n")
        sb.append("F\t").append(pruned.firstTrackedDate.orEmpty()).append('\n')
        sb.append("P")
        for (pkg in packages.keys) {
            sb.append('\t').append(pkg)
        }
        sb.append('\n')

        val sortedDates = pruned.days.keys.sortedDescending()
        for (dateKey in sortedDates) {
            val appMap = pruned.days[dateKey] ?: continue
            val entries = appMap.entries
                .asSequence()
                .mapNotNull { (pkg, sec) ->
                    val idx = packages[sanitizeToken(pkg)]
                    if ((idx != null) && (sec > 0L)) idx to sec else null
                }
                .sortedByDescending { it.second }
                .toList()
            if (entries.isEmpty()) continue
            sb.append(dateKey).append('\t')
            entries.forEachIndexed { i, (idx, sec) ->
                if (i > 0) sb.append(',')
                sb.append(idx).append(':').append(sec)
            }
            sb.append('\n')
        }

        val rawBytes = sb.toString().toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gz -> gz.write(rawBytes) }
        return out.toByteArray()
    }

    fun decodeGzip(bytes: ByteArray): HistoryData {
        if (bytes.isEmpty()) return HistoryData(null, emptyMap())
        val text = GZIPInputStream(ByteArrayInputStream(bytes)).bufferedReader(Charsets.UTF_8).use {
            it.readText()
        }
        val lines = text.lines()
        if (lines.isEmpty() || lines[0] != "V1") {
            return HistoryData(null, emptyMap())
        }

        var firstTracked: String? = null
        var pkgTable: List<String> = emptyList()
        val days = LinkedHashMap<String, MutableMap<String, Long>>()

        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isBlank()) continue
            val parts = line.split('\t')
            when (parts[0]) {
                "F" -> {
                    val value = parts.getOrNull(1)?.trim().orEmpty()
                    if (parseDateKey(value) != null) firstTracked = value
                }
                "P" -> {
                    pkgTable = if (parts.size > 1) parts.subList(1, parts.size) else emptyList()
                }
                else -> {
                    val dateKey = parts[0].trim()
                    if (parseDateKey(dateKey) == null) continue
                    val payload = parts.getOrNull(1).orEmpty()
                    if (payload.isEmpty()) continue
                    val appMap = days.getOrPut(dateKey) { LinkedHashMap() }
                    for (pair in payload.split(',')) {
                        val colon = pair.indexOf(':')
                        if (colon <= 0) continue
                        val idx = pair.substring(0, colon).toIntOrNull() ?: continue
                        val sec = pair.substring(colon + 1).toLongOrNull() ?: continue
                        val pkg = pkgTable.getOrNull(idx) ?: continue
                        if (sec > 0L) {
                            appMap[pkg] = (appMap[pkg] ?: 0L) + sec
                        }
                    }
                }
            }
        }
        return HistoryData(firstTracked, days)
    }

    fun pruneOldDays(
        data: HistoryData,
        referenceToday: LocalDate = LocalDate.now(),
        maxDays: Int = MAX_RETENTION_DAYS,
    ): HistoryData {
        val cutoff = referenceToday.minusDays(maxDays.toLong())
        val kept = LinkedHashMap<String, Map<String, Long>>()
        for ((dateKey, map) in data.days) {
            val parsed = parseDateKey(dateKey) ?: continue
            if (!parsed.isBefore(cutoff)) {
                val filtered = map.filterValues { it > 0L }
                if (filtered.isNotEmpty()) kept[dateKey] = filtered
            }
        }
        val earliestDataDate = kept.keys.mapNotNull { parseDateKey(it) }.minOrNull()
        val existingFirst = data.firstTrackedDate?.let { parseDateKey(it) }
        val resolvedFirst = listOfNotNull(existingFirst, earliestDataDate).minOrNull()
        return HistoryData(
            firstTrackedDate = resolvedFirst?.let { formatDateKey(it) },
            days = kept,
        )
    }

    fun buildWeeklySummary(
        data: HistoryData,
        endDate: LocalDate,
        windowDays: Int = 7,
        excludedPackages: Set<String> = emptySet(),
    ): WeeklySummary {
        val count = windowDays.coerceAtLeast(1)
        val startDate = endDate.minusDays((count - 1).toLong())
        val dailyTotals = ArrayList<Pair<LocalDate, Long>>(count)
        val appTotals = HashMap<String, Long>()
        var totalSec = 0L

        for (offset in 0 until count) {
            val date = startDate.plusDays(offset.toLong())
            val key = formatDateKey(date)
            val dayMap = data.days[key].orEmpty()
            var daySum = 0L
            for ((pkg, sec) in dayMap) {
                if ((sec <= 0L) || (pkg in excludedPackages) || pkg.startsWith("com.takeabreak")) {
                    continue
                }
                daySum += sec
                appTotals[pkg] = (appTotals[pkg] ?: 0L) + sec
            }
            dailyTotals.add(date to daySum)
            totalSec += daySum
        }

        val firstDate = data.firstTrackedDate?.let { parseDateKey(it) }
        val trackedDaysCount = if (firstDate == null) {
            // Fall back to count of days in the window if no first-tracked marker exists yet.
            val earliestInWindow = dailyTotals.firstOrNull { it.second > 0L }?.first
            if (earliestInWindow == null) {
                1
            } else {
                (java.time.temporal.ChronoUnit.DAYS.between(earliestInWindow, endDate).toInt() + 1)
                    .coerceIn(1, count)
            }
        } else if (firstDate.isAfter(endDate)) {
            1
        } else {
            val effectiveStart = if (firstDate.isAfter(startDate)) firstDate else startDate
            (java.time.temporal.ChronoUnit.DAYS.between(effectiveStart, endDate).toInt() + 1)
                .coerceIn(1, count)
        }

        val sortedApps = appTotals.entries
            .asSequence()
            .filter { it.value > 0L }
            .sortedByDescending { it.value }
            .map { it.key to it.value }
            .toList()

        return WeeklySummary(
            startDate = startDate,
            endDate = endDate,
            dailyTotalsSec = dailyTotals,
            totalSec = totalSec,
            trackedDaysCount = trackedDaysCount,
            avgPerDaySec = totalSec / trackedDaysCount.coerceAtLeast(1),
            appTotalsSec = sortedApps,
        )
    }

    /** Formats a concise SMS detailing average daily screen time and top 5 apps for the week. */
    fun formatWeeklySummarySms(
        summary: WeeklySummary,
        labelResolver: (String) -> String,
    ): String {
        val range = formatDateRange(summary.startDate, summary.endDate)
        if (summary.totalSec <= 0L || summary.topFiveApps.isEmpty()) {
            return "Take a Break weekly summary ($range): No app usage recorded."
        }
        val avg = formatCompactSeconds(summary.avgPerDaySec)
        val total = formatCompactSeconds(summary.totalSec)
        val topList = summary.topFiveApps.mapIndexed { idx, (pkg, sec) ->
            "${idx + 1}. ${labelResolver(pkg)} (${formatCompactSeconds(sec)})"
        }.joinToString(", ")
        return "Take a Break weekly summary ($range): Avg $avg/day (total $total). Top apps: $topList."
    }

    fun formatCsv(
        data: HistoryData,
        excludedPackages: Set<String>,
        labelResolver: (String) -> String,
    ): String {
        val sb = StringBuilder()
        sb.append("date,app_name,package_name,seconds,formatted\n")
        val sortedDates = data.days.keys.sortedDescending()
        for (dateKey in sortedDates) {
            val date = parseDateKey(dateKey) ?: continue
            val isoDate = date.format(ISO_DATE_FORMAT)
            val appMap = data.days[dateKey] ?: continue
            val entries = appMap.entries
                .asSequence()
                .filter { (pkg, sec) ->
                    (sec > 0L) && (pkg !in excludedPackages) && !pkg.startsWith("com.takeabreak")
                }
                .sortedByDescending { it.value }
            for ((pkg, sec) in entries) {
                val label = labelResolver(pkg)
                sb.append(isoDate).append(',')
                sb.append(escapeCsv(label)).append(',')
                sb.append(escapeCsv(pkg)).append(',')
                sb.append(sec).append(',')
                sb.append(escapeCsv(UsageText.format(sec * 1000L))).append('\n')
            }
        }
        return sb.toString()
    }

    fun formatTextReport(
        data: HistoryData,
        summary: WeeklySummary,
        generatedOn: LocalDate,
        excludedPackages: Set<String>,
        labelResolver: (String) -> String,
    ): String {
        val sb = StringBuilder()
        sb.append("Take a Break - Screen Time Export (")
            .append(generatedOn.format(ISO_DATE_FORMAT))
            .append(")\n")
        sb.append("==================================================\n\n")
        sb.append("Weekly Summary (")
            .append(formatDateRange(summary.startDate, summary.endDate))
            .append(")\n")
        sb.append("Total screen time: ")
            .append(UsageText.format(summary.totalSec * 1000L))
            .append('\n')
        val avgSuffix = if (summary.trackedDaysCount < 7) {
            " (across ${summary.trackedDaysCount} tracked day${if (summary.trackedDaysCount == 1) "" else "s"})"
        } else {
            " (7-day average)"
        }
        sb.append("Average per day: ")
            .append(UsageText.format(summary.avgPerDaySec * 1000L))
            .append(avgSuffix)
            .append("\n\n")

        sb.append("Top 5 Apps This Week:\n")
        if (summary.topFiveApps.isEmpty()) {
            sb.append("  (none recorded)\n")
        } else {
            summary.topFiveApps.forEachIndexed { idx, (pkg, sec) ->
                sb.append("  ")
                    .append(idx + 1)
                    .append(". ")
                    .append(labelResolver(pkg))
                    .append(" - ")
                    .append(UsageText.format(sec * 1000L))
                    .append('\n')
            }
        }

        sb.append("\nAll Recorded Daily History:\n")
        val sortedDates = data.days.keys.sortedDescending()
        if (sortedDates.isEmpty()) {
            sb.append("  (no daily history recorded yet)\n")
        } else {
            for (dateKey in sortedDates) {
                val date = parseDateKey(dateKey) ?: continue
                val appMap = data.days[dateKey] ?: continue
                val entries = appMap.entries
                    .asSequence()
                    .filter { (pkg, sec) ->
                        (sec > 0L) && (pkg !in excludedPackages) && !pkg.startsWith("com.takeabreak")
                    }
                    .sortedByDescending { it.value }
                    .toList()
                if (entries.isEmpty()) continue
                val dayTotal = entries.sumOf { it.value }
                sb.append('\n')
                    .append(date.format(ISO_DATE_FORMAT))
                    .append(" (")
                    .append(date.format(SHORT_DAY_LABEL))
                    .append(") - Total: ")
                    .append(UsageText.format(dayTotal * 1000L))
                    .append('\n')
                for ((pkg, sec) in entries) {
                    sb.append("  - ")
                        .append(labelResolver(pkg))
                        .append(": ")
                        .append(UsageText.format(sec * 1000L))
                        .append('\n')
                }
            }
        }
        return sb.toString()
    }

    fun formatDateRange(start: LocalDate, end: LocalDate): String =
        "${start.format(SHORT_MONTH_DAY)} - ${end.format(SHORT_MONTH_DAY)}"

    fun formatShortDay(date: LocalDate): String = date.format(SHORT_DAY_LABEL)

    /** Compact duration for SMS (e.g. "2h 15m", "48m", "< 1m"). */
    fun formatCompactSeconds(seconds: Long): String {
        if (seconds <= 0L) return "0m"
        if (seconds < 60L) return "< 1m"
        val totalMinutes = (seconds + 30L) / 60L
        val hours = totalMinutes / 60L
        val mins = totalMinutes % 60L
        return when {
            (hours > 0L) && (mins > 0L) -> "${hours}h ${mins}m"
            hours > 0L -> "${hours}h"
            else -> "${mins}m"
        }
    }

    private fun escapeCsv(value: String): String {
        val needsQuotes = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        if (!needsQuotes) return value
        return "\"" + value.replace("\"", "\"\"") + "\""
    }

    private fun sanitizeToken(raw: String): String =
        raw.replace("\t", "").replace("\n", "").replace("\r", "").trim()
}
