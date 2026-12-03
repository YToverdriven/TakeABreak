package com.takeabreak.controller

import android.app.Activity
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

class TimeSpentActivity : Activity() {
    private lateinit var todayTabBtn: Button
    private lateinit var weeklyTabBtn: Button
    private lateinit var subtitleNotice: TextView
    private lateinit var container: LinearLayout

    private var selectedTab = TAB_TODAY
    /** 0 = 7-day window ending today, 1 = previous 7 days, etc. */
    private var weekOffset = 0
    private var showAllWeeklyApps = false
    private var activeDialog: Dialog? = null

    private val usageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (::container.isInitialized && ((selectedTab == TAB_TODAY) || (weekOffset == 0))) {
                renderActiveTab()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            usageReceiver,
            IntentFilter(AppLockAccessibilityService.ACTION_USAGE_UPDATED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStop() {
        try {
            unregisterReceiver(usageReceiver)
        } catch (_: Exception) {
        }
        if (!isChangingConfigurations) {
            dismissActiveDialog()
        }
        super.onStop()
    }

    override fun onDestroy() {
        dismissActiveDialog()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        noteControllerVisible()
        UsageHistoryStore.checkpointToday(this)
        if (::container.isInitialized) renderActiveTab()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, selectedTab)
        outState.putInt(STATE_WEEK_OFFSET, weekOffset)
        outState.putBoolean(STATE_SHOW_ALL_APPS, showAllWeeklyApps)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (savedInstanceState != null) {
            selectedTab = savedInstanceState.getInt(STATE_TAB, TAB_TODAY)
            weekOffset = savedInstanceState.getInt(STATE_WEEK_OFFSET, 0).coerceAtLeast(0)
            showAllWeeklyApps = savedInstanceState.getBoolean(STATE_SHOW_ALL_APPS, false)
        }

        val dp = { value: Float -> AeroGlassUi.dp(this, value) }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val title = AeroGlassUi.createTitle(this, getString(R.string.time_spent_title))

        // Segmented Liquid Glass tab bar: Today | Weekly Summary
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(6f)
            }
        }

        todayTabBtn = createTabButton(getString(R.string.time_spent_tab_today)) {
            if (selectedTab != TAB_TODAY) {
                selectedTab = TAB_TODAY
                refreshTabStyles()
                renderActiveTab()
            }
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6f)
        }

        weeklyTabBtn = createTabButton(getString(R.string.time_spent_tab_weekly)) {
            if (selectedTab != TAB_WEEKLY) {
                selectedTab = TAB_WEEKLY
                refreshTabStyles()
                renderActiveTab()
            }
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(6f)
        }

        tabRow.addView(todayTabBtn)
        tabRow.addView(weeklyTabBtn)

        subtitleNotice = AeroGlassUi.createGlassNotice(
            this,
            "",
            isWarning = false,
        ).apply {
            gravity = Gravity.START
        }

        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val scroll = ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(container)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ).apply {
                topMargin = dp(8f)
            }
        }

        root.addView(menuBackButton())
        root.addView(title)
        root.addView(tabRow)
        root.addView(subtitleNotice)
        root.addView(scroll)

        setContentView(AeroGlassUi.wrapFixedScreen(this, root))
        refreshTabStyles()
        renderActiveTab()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_EXPORT_CSV -> writeExportToUri(uri, asCsv = true)
            REQ_EXPORT_TXT -> writeExportToUri(uri, asCsv = false)
        }
    }

    private fun createTabButton(label: String, onClick: () -> Unit): Button =
        AeroGlassUi.createCompactGlassButton(
            this,
            label,
            AeroGlassUi.GlassTone.LIQUID_FROST,
            onClick,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
            val dp = { value: Float -> AeroGlassUi.dp(this@TimeSpentActivity, value) }
            minHeight = dp(46f)
            minimumHeight = dp(46f)
        }

    private fun refreshTabStyles() {
        val todaySelected = (selectedTab == TAB_TODAY)
        todayTabBtn.background = AeroGlassUi.createCompactGlassButton(
            this,
            "",
            if (todaySelected) AeroGlassUi.GlassTone.LIQUID_SKY else AeroGlassUi.GlassTone.LIQUID_FROST,
        ) {}.background
        weeklyTabBtn.background = AeroGlassUi.createCompactGlassButton(
            this,
            "",
            if (!todaySelected) AeroGlassUi.GlassTone.LIQUID_SKY else AeroGlassUi.GlassTone.LIQUID_FROST,
        ) {}.background

        subtitleNotice.text = if (todaySelected) {
            "Today only. Resets at midnight and archives automatically into your Weekly Summary. Time on the block screen is not counted."
        } else {
            "7-day screen time breakdown, daily average, and top apps. Stored locally in compact encrypted storage."
        }
    }

    private fun renderActiveTab() {
        if (selectedTab == TAB_TODAY) {
            loadTodayUsage()
        } else {
            loadWeeklySummary()
        }
    }

    // ------------------------------------------------------------------ Today tab

    private fun loadTodayUsage() {
        val dp = { value: Float -> AeroGlassUi.dp(this, value) }
        container.removeAllViews()
        val usageMap = Prefs.getAllUsageMs(this)
        val excluded = AppList.excludedLauncherAndImePackages(this)
        val entries = usageMap.entries
            .asSequence()
            .filter { (pkg, ms) -> (pkg !in excluded) && !pkg.startsWith("com.takeabreak") && (ms > 0L) }
            .map { (pkg, ms) -> Triple(appLabel(pkg), ms, (ms / 60_000L).toInt()) }
            .sortedByDescending { it.second }
            .toList()

        if (entries.isEmpty()) {
            container.addView(buildEmptyCard(getString(R.string.time_spent_empty)))
            return
        }

        val totalTodayMs = entries.sumOf { it.second }
        val totalCard = AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(10f)
            }
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18f), dp(12f), dp(18f), dp(12f))
        }
        totalCard.addView(
            TextView(this).apply {
                text = "Total today"
                textSize = 15f
                typeface = AeroGlassUi.minimalistFont(light = false)
                setTextColor(AeroGlassUi.TEXT_SECONDARY)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        totalCard.addView(
            TextView(this).apply {
                text = UsageText.format(totalTodayMs)
                textSize = 18f
                typeface = AeroGlassUi.minimalistFont(light = true)
                setTextColor(AeroGlassUi.TEXT_BLACK)
            },
        )
        container.addView(totalCard)

        val listCard = AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
            setPadding(dp(16f), dp(12f), dp(16f), dp(14f))
        }

        val maxMs = entries.maxOfOrNull { it.second } ?: 1L
        entries.forEachIndexed { index, (label, ms, minutes) ->
            if (index > 0) {
                listCard.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 6f))
            }
            listCard.addView(buildBarRow(label, UsageText.format(ms), ms, maxMs, colorForMinutes(minutes)))
        }

        container.addView(listCard)
    }

    // ------------------------------------------------------------------ Weekly Summary tab

    private fun loadWeeklySummary() {
        val dp = { value: Float -> AeroGlassUi.dp(this, value) }
        container.removeAllViews()

        val history = UsageHistoryStore.loadWithLiveToday(this)
        val excluded = AppList.excludedLauncherAndImePackages(this)
        val today = LocalDate.now()
        val endDate = today.minusDays(weekOffset.toLong() * 7L)
        val summary = UsageHistoryCodec.buildWeeklySummary(
            data = history,
            endDate = endDate,
            windowDays = 7,
            excludedPackages = excluded,
        )

        val earliestStored = history.days.keys
            .mapNotNull { UsageHistoryCodec.parseDateKey(it) }
            .minOrNull()
        val hasOlderWeek = (earliestStored != null) && earliestStored.isBefore(summary.startDate)

        // 1. Week navigation bar
        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(10f)
            }
        }

        val prevBtn = AeroGlassUi.createCompactGlassButton(
            this,
            "\u2039 Prev",
            AeroGlassUi.GlassTone.LIQUID_FROST,
        ) {
            weekOffset += 1
            showAllWeeklyApps = false
            loadWeeklySummary()
        }.apply {
            isEnabled = hasOlderWeek
        }

        val rangeLabel = TextView(this).apply {
            text = UsageHistoryCodec.formatDateRange(summary.startDate, summary.endDate)
            textSize = 15.5f
            typeface = AeroGlassUi.minimalistFont(light = false)
            setTextColor(AeroGlassUi.TEXT_BLACK)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val nextBtn = AeroGlassUi.createCompactGlassButton(
            this,
            "Next \u203A",
            AeroGlassUi.GlassTone.LIQUID_FROST,
        ) {
            if (weekOffset > 0) {
                weekOffset -= 1
                showAllWeeklyApps = false
                loadWeeklySummary()
            }
        }.apply {
            isEnabled = weekOffset > 0
        }

        navRow.addView(prevBtn)
        navRow.addView(rangeLabel)
        navRow.addView(nextBtn)
        container.addView(navRow)

        if (summary.totalSec <= 0L) {
            container.addView(buildEmptyCard(getString(R.string.weekly_summary_empty)))
        } else {
            // 2. Overview card: Daily Average | 7-Day Total
            val overviewCard = AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = dp(12f)
                }
            }

            val statsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val avgCaption = if (summary.trackedDaysCount < 7) {
                "Daily Avg (${summary.trackedDaysCount}d)"
            } else {
                "Daily Average"
            }
            statsRow.addView(
                buildStatColumn(
                    UsageHistoryCodec.formatCompactSeconds(summary.avgPerDaySec),
                    avgCaption,
                ),
            )
            statsRow.addView(
                View(this).apply {
                    setBackgroundColor(AeroGlassUi.DIVIDER_GLASS)
                    layoutParams = LinearLayout.LayoutParams(dp(1f), dp(38f)).apply {
                        marginStart = dp(8f)
                        marginEnd = dp(8f)
                    }
                },
            )
            statsRow.addView(
                buildStatColumn(
                    UsageHistoryCodec.formatCompactSeconds(summary.totalSec),
                    "7-Day Total",
                ),
            )
            overviewCard.addView(statsRow)
            container.addView(overviewCard)

            // 3. Top Apps card
            val appsCard = AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = dp(12f)
                }
                setPadding(dp(16f), dp(12f), dp(16f), dp(14f))
            }

            val appsToShow = if (showAllWeeklyApps) summary.appTotalsSec else summary.topFiveApps
            val appsHeader = if (showAllWeeklyApps) {
                "All apps this week (${summary.appTotalsSec.size})"
            } else {
                "Top 5 apps this week"
            }
            appsCard.addView(AeroGlassUi.createSectionTitle(this, appsHeader))

            val maxAppSec = summary.appTotalsSec.firstOrNull()?.second?.coerceAtLeast(1L) ?: 1L
            appsToShow.forEachIndexed { index, (pkg, sec) ->
                if (index > 0) {
                    appsCard.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 6f))
                }
                val avgDailyMinutes = ((sec / summary.trackedDaysCount.coerceAtLeast(1)) / 60L).toInt()
                appsCard.addView(
                    buildBarRow(
                        label = "${index + 1}. ${appLabel(pkg)}",
                        durationText = UsageText.format(sec * 1000L),
                        value = sec,
                        maxValue = maxAppSec,
                        barColor = colorForMinutes(avgDailyMinutes),
                    ),
                )
            }

            if (summary.appTotalsSec.size > 5) {
                val toggleBtn = AeroGlassUi.createCompactGlassButton(
                    this,
                    if (showAllWeeklyApps) "Show Top 5 Only" else "Show All ${summary.appTotalsSec.size} Apps",
                    AeroGlassUi.GlassTone.LIQUID_FROST,
                ) {
                    showAllWeeklyApps = !showAllWeeklyApps
                    loadWeeklySummary()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        topMargin = dp(10f)
                    }
                }
                appsCard.addView(toggleBtn)
            }
            container.addView(appsCard)

            // 4. Daily Breakdown card (7 days)
            val dailyCard = AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = dp(12f)
                }
                setPadding(dp(16f), dp(12f), dp(16f), dp(14f))
            }
            dailyCard.addView(AeroGlassUi.createSectionTitle(this, "Daily breakdown"))

            val maxDaySec = summary.dailyTotalsSec.maxOfOrNull { it.second }?.coerceAtLeast(1L) ?: 1L
            summary.dailyTotalsSec.asReversed().forEachIndexed { index, (date, sec) ->
                if (index > 0) {
                    dailyCard.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 5f))
                }
                val dayLabel = if (date == today) {
                    "Today (${UsageHistoryCodec.formatShortDay(date)})"
                } else {
                    UsageHistoryCodec.formatShortDay(date)
                }
                val valueText = if (sec > 0L) UsageText.format(sec * 1000L) else "0 sec"
                dailyCard.addView(
                    buildBarRow(
                        label = dayLabel,
                        durationText = valueText,
                        value = sec,
                        maxValue = maxDaySec,
                        barColor = colorForMinutes((sec / 60L).toInt()),
                    ),
                )
            }
            container.addView(dailyCard)
        }

        // 5. Export button + storage transparency note
        val exportBtn = AeroGlassUi.createGlassButton(
            this,
            "Export Usage Data (CSV / Text)",
            AeroGlassUi.GlassTone.LIQUID_CLEAR,
        ) {
            showExportDialog()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(4f)
        }
        container.addView(exportBtn)

        val storedDays = history.days.size
        val sizeBytes = UsageHistoryStore.storageSizeBytes(this)
        val sizeText = when {
            sizeBytes <= 0L -> "not yet written"
            sizeBytes < 1024L -> "$sizeBytes B"
            else -> String.format(Locale.US, "%.1f KB", sizeBytes / 1024.0)
        }
        val storageCaption = AeroGlassUi.createCaptionText(
            this,
            "Encrypted local history: $storedDays day${if (storedDays == 1) "" else "s"} stored ($sizeText). Up to ${UsageHistoryCodec.MAX_RETENTION_DAYS} days kept offline on this device.",
            centered = true,
        ).apply {
            setPadding(dp(8f), dp(6f), dp(8f), dp(8f))
        }
        container.addView(storageCaption)
    }

    // ------------------------------------------------------------------ Export (Storage Access Framework)

    private fun showExportDialog() {
        dismissActiveDialog()
        val dialog = AeroGlassUi.createGlassDialog(
            context = this,
            title = "Export Usage Data",
            message = "Choose a format to save your recorded screen-time history. No storage permission is needed — Android lets you pick the save location.",
            positiveText = "CSV (.csv)",
            onPositive = { dlg ->
                dlg.dismiss()
                launchCreateDocument(asCsv = true)
            },
            neutralText = "Text (.txt)",
            onNeutral = { dlg ->
                dlg.dismiss()
                launchCreateDocument(asCsv = false)
            },
            negativeText = "Cancel",
            onNegative = { it.dismiss() },
        )
        activeDialog = dialog
        dialog.show()
    }

    private fun launchCreateDocument(asCsv: Boolean) {
        val stamp = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
        val fileName = if (asCsv) "takeabreak-usage-$stamp.csv" else "takeabreak-summary-$stamp.txt"
        val mime = if (asCsv) "text/csv" else "text/plain"
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mime
            putExtra(Intent.EXTRA_TITLE, fileName)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, if (asCsv) REQ_EXPORT_CSV else REQ_EXPORT_TXT)
        } catch (_: Exception) {
            Toast.makeText(this, "No file picker available on this device", Toast.LENGTH_LONG).show()
        }
    }

    private fun writeExportToUri(uri: Uri, asCsv: Boolean) {
        try {
            UsageHistoryStore.checkpointToday(this)
            val history = UsageHistoryStore.loadWithLiveToday(this)
            val excluded = AppList.excludedLauncherAndImePackages(this)
            val today = LocalDate.now()
            val content = if (asCsv) {
                UsageHistoryCodec.formatCsv(history, excluded) { pkg -> appLabel(pkg) }
            } else {
                val summary = UsageHistoryCodec.buildWeeklySummary(
                    data = history,
                    endDate = today.minusDays(weekOffset.toLong() * 7L),
                    windowDays = 7,
                    excludedPackages = excluded,
                )
                UsageHistoryCodec.formatTextReport(history, summary, today, excluded) { pkg -> appLabel(pkg) }
            }
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: throw IllegalStateException("Could not open output stream")
            Toast.makeText(
                this,
                if (asCsv) "Exported CSV successfully" else "Exported text summary successfully",
                Toast.LENGTH_LONG,
            ).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ------------------------------------------------------------------ Shared UI helpers

    private fun buildEmptyCard(message: String): LinearLayout {
        val dp = { value: Float -> AeroGlassUi.dp(this, value) }
        return AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(10f)
            }
            setPadding(dp(20f), dp(24f), dp(20f), dp(24f))
            addView(
                AeroGlassUi.createBodyText(
                    this@TimeSpentActivity,
                    message,
                    centered = true,
                    secondary = true,
                ).apply {
                    setPadding(0, 0, 0, 0)
                },
            )
        }
    }

    private fun buildStatColumn(valueText: String, caption: String): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(
                TextView(this@TimeSpentActivity).apply {
                    text = valueText
                    textSize = 24f
                    typeface = AeroGlassUi.minimalistFont(light = true)
                    setTextColor(AeroGlassUi.TEXT_BLACK)
                    gravity = Gravity.CENTER
                },
            )
            addView(
                TextView(this@TimeSpentActivity).apply {
                    text = caption
                    textSize = 13f
                    typeface = AeroGlassUi.minimalistFont(light = false)
                    letterSpacing = 0.015f
                    setTextColor(AeroGlassUi.TEXT_SECONDARY)
                    gravity = Gravity.CENTER
                },
            )
        }

    private fun buildBarRow(
        label: String,
        durationText: String,
        value: Long,
        maxValue: Long,
        barColor: Int,
    ): LinearLayout {
        val dp = { valueDp: Float -> AeroGlassUi.dp(this, valueDp) }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2f), dp(4f), dp(2f), dp(4f))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6f))
        }

        val nameTv = TextView(this).apply {
            text = label
            textSize = 15f
            typeface = AeroGlassUi.minimalistFont(light = false)
            setTextColor(AeroGlassUi.TEXT_BLACK)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val durationTv = TextView(this).apply {
            text = durationText
            textSize = 14f
            typeface = AeroGlassUi.minimalistFont(light = false)
            setTextColor(AeroGlassUi.TEXT_SECONDARY)
        }

        headerRow.addView(nameTv)
        headerRow.addView(durationTv)

        val barTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = AeroGlassUi.createGlassBarTrackDrawable(this@TimeSpentActivity)
            setPadding(dp(3f), dp(3f), dp(3f), dp(4f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(20f),
            )
        }

        val fraction = if (value <= 0L) {
            0f
        } else {
            (value.toFloat() / maxValue.coerceAtLeast(1L).toFloat()).coerceIn(0.04f, 1f)
        }
        if (fraction > 0f) {
            val bar = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    fraction,
                )
                background = AeroGlassUi.createGlassBarFillDrawable(
                    this@TimeSpentActivity,
                    barColor,
                )
            }
            barTrack.addView(bar)
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.MATCH_PARENT,
                (1f - fraction).coerceAtLeast(0f),
            )
        }
        barTrack.addView(spacer)

        row.addView(headerRow)
        row.addView(barTrack)
        return row
    }

    private fun appLabel(pkg: String): String = try {
        val info = packageManager.getApplicationInfo(pkg, 0)
        packageManager.getApplicationLabel(info).toString()
    } catch (_: Exception) {
        pkg
    }

    private fun colorForMinutes(minutes: Int): Int {
        val hours = minutes / 60.0
        return when {
            hours < 1.0 -> Color.rgb(112, 188, 226)
            hours < 2.0 -> Color.rgb(245, 168, 122)
            hours < 3.0 -> Color.rgb(236, 118, 112)
            hours < 4.0 -> Color.rgb(214, 72, 78)
            else -> Color.rgb(198, 40, 62)
        }
    }

    private fun dismissActiveDialog() {
        val d = activeDialog
        activeDialog = null
        if ((d != null) && d.isShowing) {
            try {
                d.dismiss()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAB_TODAY = 0
        private const val TAB_WEEKLY = 1
        private const val STATE_TAB = "selected_tab"
        private const val STATE_WEEK_OFFSET = "week_offset"
        private const val STATE_SHOW_ALL_APPS = "show_all_apps"
        private const val REQ_EXPORT_CSV = 3101
        private const val REQ_EXPORT_TXT = 3102
    }
}
