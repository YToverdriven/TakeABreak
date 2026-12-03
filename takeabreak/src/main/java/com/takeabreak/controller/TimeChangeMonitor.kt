package com.takeabreak.controller

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.edit
import java.util.TimeZone
import kotlin.math.abs

/**
 * Monitors device wall-clock and time-zone manipulation by comparing wall time
 * ([System.currentTimeMillis]) against monotonic uptime ([SystemClock.elapsedRealtime])
 * anchored per boot ([Settings.Global.BOOT_COUNT]).
 *
 * False-positive protections:
 *  - Normal NTP/NITZ drift (< 2 minutes) is ignored.
 *  - Daylight Saving Time (DST) transitions keep the same TimeZone ID and UTC epoch, so
 *    DST never triggers a false alert.
 *  - Anti-creep re-anchoring: the anchor only silently refreshes when drift is tiny (< 15s)
 *    and at least 1 hour has elapsed, so repeated small manual nudges (e.g. +1 min twice)
 *    accumulate and still trigger an alert.
 */
object TimeChangeMonitor {
    private const val TAG = "TakeABreak"
    private const val PREFS = "time_monitor"
    private const val KEY_WALL_MS = "anchor_wall_ms"
    private const val KEY_ELAPSED_MS = "anchor_elapsed_ms"
    private const val KEY_BOOT_COUNT = "anchor_boot_count"
    private const val KEY_TZ_ID = "anchor_tz_id"
    private const val KEY_TZ_OFFSET_MS = "anchor_tz_offset_ms"
    private const val KEY_LAST_ALERT = "last_alert_summary"

    const val JUMP_THRESHOLD_MS = 2 * 60_000L
    const val REANCHOR_MAX_DRIFT_MS = 15_000L
    const val REANCHOR_INTERVAL_MS = 60 * 60_000L

    data class Anchor(
        val wallMs: Long,
        val elapsedMs: Long,
        val bootCount: Int,
        val tzId: String,
        val tzOffsetMs: Int,
    )

    data class Evaluation(
        val alertMessage: String?,
        val shouldReanchor: Boolean,
    )

    @Volatile
    private var cachedAnchor: Anchor? = null

    /**
     * Pure evaluation function (unit-testable on JVM) comparing [anchor] against current
     * clock/timezone readings.
     */
    fun evaluate(
        anchor: Anchor?,
        wallNow: Long,
        elapsedNow: Long,
        bootCount: Int,
        tzId: String,
        tzOffsetMs: Int,
        autoTimeEnabled: Boolean,
        autoTimeZoneEnabled: Boolean,
    ): Evaluation {
        if (anchor == null) {
            return Evaluation(alertMessage = null, shouldReanchor = true)
        }

        val sameBoot = if ((bootCount >= 0) && (anchor.bootCount >= 0)) {
            (bootCount == anchor.bootCount) && (elapsedNow >= anchor.elapsedMs)
        } else {
            elapsedNow >= anchor.elapsedMs
        }

        val alerts = mutableListOf<String>()
        var reanchor = false

        if (sameBoot) {
            val expectedWall = anchor.wallMs + (elapsedNow - anchor.elapsedMs)
            val deltaMs = wallNow - expectedWall
            if (abs(deltaMs) >= JUMP_THRESHOLD_MS) {
                val autoNote = if (autoTimeEnabled) "automatic time is ON" else "automatic time is OFF"
                alerts.add(
                    "Device clock was changed (${formatSignedDelta(deltaMs)}; $autoNote)",
                )
                reanchor = true
            } else if ((abs(deltaMs) < REANCHOR_MAX_DRIFT_MS) &&
                ((elapsedNow - anchor.elapsedMs) >= REANCHOR_INTERVAL_MS)
            ) {
                // Periodically refresh anchor only when drift is negligible (normal crystal/NTP),
                // so small repeated manual nudges still accumulate past JUMP_THRESHOLD_MS.
                reanchor = true
            }
        } else {
            // Across a reboot, forward time elapsed while powered off is expected,
            // but moving the clock backward is still manipulation.
            val deltaMs = wallNow - anchor.wallMs
            if (deltaMs <= -JUMP_THRESHOLD_MS) {
                val autoNote = if (autoTimeEnabled) "automatic time is ON" else "automatic time is OFF"
                alerts.add(
                    "Device clock moved backward (${formatSignedDelta(deltaMs)}; $autoNote)",
                )
            }
            reanchor = true
        }

        // DST transitions keep the exact same tzId (e.g. "America/Los_Angeles"), so checking
        // both tzId change AND offset change catches timezone manipulation with zero DST noise.
        if (anchor.tzId.isNotEmpty() && (tzId != anchor.tzId) && (tzOffsetMs != anchor.tzOffsetMs)) {
            val offsetDiffMin = (tzOffsetMs - anchor.tzOffsetMs) / 60_000
            val autoTzNote = if (autoTimeZoneEnabled) "automatic time zone is ON" else "automatic time zone is OFF"
            alerts.add(
                "Device time zone changed (${anchor.tzId} -> $tzId, ${formatSignedMinutes(offsetDiffMin)}; $autoTzNote)",
            )
            reanchor = true
        } else if (tzId != anchor.tzId || tzOffsetMs != anchor.tzOffsetMs) {
            // Update stored tz offset silently on DST transition or alias rename.
            reanchor = true
        }

        val msg = if (alerts.isEmpty()) {
            null
        } else {
            "ALERT: ${alerts.joinToString("; ")}."
        }
        return Evaluation(alertMessage = msg, shouldReanchor = reanchor)
    }

    /** Checks for clock/timezone manipulation, updates the anchor as needed, and reports alerts. */
    @Synchronized
    fun check(context: Context, reason: String) {
        val app = context.applicationContext
        val wallNow = System.currentTimeMillis()
        val elapsedNow = SystemClock.elapsedRealtime()
        val bootCount = currentBootCount(app)
        val tz = TimeZone.getDefault()
        val tzId = tz.id
        val tzOffsetMs = tz.getOffset(wallNow)

        val anchor = loadAnchor(app)
        val result = evaluate(
            anchor = anchor,
            wallNow = wallNow,
            elapsedNow = elapsedNow,
            bootCount = bootCount,
            tzId = tzId,
            tzOffsetMs = tzOffsetMs,
            autoTimeEnabled = isAutoTimeEnabled(app),
            autoTimeZoneEnabled = isAutoTimeZoneEnabled(app),
        )

        if (result.shouldReanchor) {
            saveAnchor(app, Anchor(wallNow, elapsedNow, bootCount, tzId, tzOffsetMs))
        }

        val alert = result.alertMessage
        if (alert != null) {
            Log.w(TAG, "Time manipulation detected ($reason): $alert")
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
                putString(KEY_LAST_ALERT, alert)
            }
            PeerLink.reportTimeChange(app, alert)
        }
    }

    fun currentBootCount(context: Context): Int = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    } catch (_: Exception) {
        -1
    }

    fun isAutoTimeEnabled(context: Context): Boolean = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME, 1) != 0
    } catch (_: Exception) {
        true
    }

    fun isAutoTimeZoneEnabled(context: Context): Boolean = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME_ZONE, 1) != 0
    } catch (_: Exception) {
        true
    }

    fun formatSignedDelta(deltaMs: Long): String {
        val sign = if (deltaMs >= 0L) "+" else "-"
        val totalMinutes = (abs(deltaMs) + 30_000L) / 60_000L
        val days = totalMinutes / (24L * 60L)
        val hours = (totalMinutes % (24L * 60L)) / 60L
        val mins = totalMinutes % 60L
        return when {
            (days > 0L) && (hours > 0L) -> "$sign${days}d ${hours}h"
            days > 0L -> "$sign${days}d"
            (hours > 0L) && (mins > 0L) -> "$sign${hours}h ${mins}m"
            hours > 0L -> "$sign${hours}h"
            else -> "$sign${mins}m"
        }
    }

    fun formatSignedMinutes(minutes: Int): String {
        val sign = if (minutes >= 0) "+" else "-"
        val absMin = abs(minutes)
        val hours = absMin / 60
        val mins = absMin % 60
        return when {
            (hours > 0) && (mins > 0) -> "$sign${hours}h ${mins}m"
            hours > 0 -> "$sign${hours}h"
            else -> "$sign${mins}m"
        }
    }

    private fun loadAnchor(context: Context): Anchor? {
        cachedAnchor?.let { return it }
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!p.contains(KEY_WALL_MS)) return null
        val anchor = Anchor(
            wallMs = p.getLong(KEY_WALL_MS, 0L),
            elapsedMs = p.getLong(KEY_ELAPSED_MS, 0L),
            bootCount = p.getInt(KEY_BOOT_COUNT, -1),
            tzId = p.getString(KEY_TZ_ID, "") ?: "",
            tzOffsetMs = p.getInt(KEY_TZ_OFFSET_MS, 0),
        )
        cachedAnchor = anchor
        return anchor
    }

    private fun saveAnchor(context: Context, anchor: Anchor) {
        cachedAnchor = anchor
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putLong(KEY_WALL_MS, anchor.wallMs)
            putLong(KEY_ELAPSED_MS, anchor.elapsedMs)
            putInt(KEY_BOOT_COUNT, anchor.bootCount)
            putString(KEY_TZ_ID, anchor.tzId)
            putInt(KEY_TZ_OFFSET_MS, anchor.tzOffsetMs)
        }
    }
}
