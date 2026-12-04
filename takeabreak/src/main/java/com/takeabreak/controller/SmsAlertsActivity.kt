package com.takeabreak.controller

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.time.DayOfWeek
import java.util.Calendar

/**
 * PIN-gated configuration page for SMS alerts: verified destination phone number, per-event
 * toggles, daily status check time (default 8:00 PM) with (?) explanation, weekly summary schedule
 * (default Sunday 9:00 AM), SMS permissions, and retry queue status.
 */
class SmsAlertsActivity : PinLockedActivity() {
    private lateinit var verifiedStatusView: TextView
    private lateinit var phoneInput: EditText
    private lateinit var sendInviteBtn: Button
    private lateinit var clearNumberBtn: Button
    private lateinit var pendingPanel: LinearLayout
    private lateinit var pendingInfoView: TextView
    private lateinit var verifyCodeInput: EditText
    private lateinit var verifyCodeBtn: Button
    private lateinit var resendInviteBtn: Button
    private lateinit var cooldownView: TextView
    private lateinit var statusView: TextView
    private lateinit var restrictedBtn: Button
    private lateinit var permBtn: Button
    private lateinit var testBtn: Button
    private lateinit var dailyTimeLabel: TextView
    private lateinit var changeTimeBtn: Button
    private lateinit var weeklyScheduleLabel: TextView
    private lateinit var changeWeeklyDayBtn: Button
    private lateinit var changeWeeklyTimeBtn: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private var cooldownTicker: Runnable? = null

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == SmsVerification.ACTION_VERIFICATION_UPDATED) {
                val verified = intent.getStringExtra(SmsVerification.EXTRA_VERIFIED_NUMBER)
                val auto = intent.getBooleanExtra(SmsVerification.EXTRA_AUTO_VERIFIED, false)
                if (!verified.isNullOrEmpty()) {
                    phoneInput.setText(verified)
                    verifyCodeInput.setText("")
                    if (auto) {
                        toast("Phone number $verified verified automatically via SMS reply!")
                    }
                }
            }
            refreshStatus()
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(SmsAlerts.ACTION_QUEUE_UPDATED)
            addAction(SmsVerification.ACTION_VERIFICATION_UPDATED)
        }
        ContextCompat.registerReceiver(
            this,
            statusReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStop() {
        stopCooldownTicker()
        try {
            unregisterReceiver(statusReceiver)
        } catch (_: Exception) {
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        noteControllerVisible()
        refreshStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isLockedOut) return

        val dp = { value: Float -> AeroGlassUi.dp(this, value) }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val title = AeroGlassUi.createTitle(this, getString(R.string.sms_alerts_title))
        val intro = AeroGlassUi.createBodyText(
            this,
            "Alerts are sent by SMS to your verified accountability partner's number. To prevent unauthorized messages, new numbers receive a welcoming invite with a 6-digit verification code.",
            secondary = true,
        )

        // Card 1: Phone Number Verification & SMS Controls
        val phoneCard = AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(12f)
            }
        }

        val phoneLabel = AeroGlassUi.createSectionTitle(this, "Alert phone number")

        verifiedStatusView = AeroGlassUi.createCaptionText(this, "").apply {
            setPadding(0, 0, 0, dp(6f))
        }

        phoneInput = AeroGlassUi.createGlassInput(
            this,
            "Phone number (e.g. +15551234567)",
            InputType.TYPE_CLASS_PHONE,
        ).apply {
            setText(Prefs.getSmsPhoneNumber(this@SmsAlertsActivity))
        }

        sendInviteBtn = AeroGlassUi.createGlassButton(
            this,
            "Send Verification Invite",
            AeroGlassUi.GlassTone.LIQUID_SKY,
        ) {
            sendVerificationInvite()
        }

        clearNumberBtn = AeroGlassUi.createGlassButton(
            this,
            "Clear Saved Number",
            AeroGlassUi.GlassTone.LIQUID_FROST,
        ) {
            clearSavedPhoneNumber()
        }

        // Inline Pending Verification Panel
        pendingPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(4f), 0, dp(4f))
        }

        pendingPanel.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 6f))
        pendingPanel.addView(AeroGlassUi.createSectionTitle(this, "Verify phone number"))

        pendingInfoView = AeroGlassUi.createCaptionText(this, "").apply {
            setPadding(0, 0, 0, dp(8f))
        }

        verifyCodeInput = AeroGlassUi.createGlassInput(
            this,
            "Enter 6-digit code",
            InputType.TYPE_CLASS_NUMBER,
        ).apply {
            filters = arrayOf(InputFilter.LengthFilter(8))
        }

        verifyCodeBtn = AeroGlassUi.createGlassButton(
            this,
            "Verify Code",
            AeroGlassUi.GlassTone.LIQUID_SKY,
        ) {
            verifyEnteredCode()
        }

        val pendingActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4f)
                bottomMargin = dp(4f)
            }
        }

        resendInviteBtn = AeroGlassUi.createCompactGlassButton(
            this,
            "Resend Invite",
            AeroGlassUi.GlassTone.LIQUID_CLEAR,
        ) {
            val pending = SmsVerification.getPending(this) ?: return@createCompactGlassButton
            triggerInviteSend(pending.phoneNumber)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6f)
            }
        }

        val cancelVerifyBtn = AeroGlassUi.createCompactGlassButton(
            this,
            "Cancel",
            AeroGlassUi.GlassTone.LIQUID_FROST,
        ) {
            SmsVerification.cancelPending(this)
            verifyCodeInput.setText("")
            toast("Pending verification cancelled")
            refreshStatus()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6f)
            }
        }

        pendingActionRow.addView(resendInviteBtn)
        pendingActionRow.addView(cancelVerifyBtn)

        pendingPanel.addView(pendingInfoView)
        pendingPanel.addView(verifyCodeInput)
        pendingPanel.addView(verifyCodeBtn)
        pendingPanel.addView(pendingActionRow)

        cooldownView = AeroGlassUi.createCaptionText(this, "").apply {
            setPadding(dp(2f), dp(4f), dp(2f), dp(6f))
            visibility = View.GONE
        }

        permBtn = AeroGlassUi.createGlassButton(
            this,
            "Grant SMS Permissions",
            AeroGlassUi.GlassTone.LIQUID_CLEAR,
        ) {
            requestSmsPermissions()
        }

        restrictedBtn = AeroGlassUi.createGlassButton(
            this,
            getString(R.string.restricted_settings_help_button),
            AeroGlassUi.GlassTone.LIQUID_FROST,
        ) {
            showSmsRestrictedHelp()
        }

        testBtn = AeroGlassUi.createGlassButton(
            this,
            "Send Test SMS",
            AeroGlassUi.GlassTone.LIQUID_FROST,
        ) {
            sendTestSms()
        }

        phoneCard.addView(phoneLabel)
        phoneCard.addView(verifiedStatusView)
        phoneCard.addView(phoneInput)
        phoneCard.addView(sendInviteBtn)
        phoneCard.addView(pendingPanel)
        phoneCard.addView(cooldownView)
        phoneCard.addView(clearNumberBtn)
        phoneCard.addView(permBtn)
        phoneCard.addView(restrictedBtn)
        phoneCard.addView(testBtn)

        // Card 2: Event Toggles
        val togglesCard = AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(12f)
            }
        }

        val togglesHeader = AeroGlassUi.createSectionTitle(this, "Send an SMS when:")

        val newAppCb = AeroGlassUi.createGlassCheckBox(
            this,
            "A new app is installed",
            Prefs.isAlertNewAppEnabled(this),
        ) { checked ->
            Prefs.setAlertNewAppEnabled(this@SmsAlertsActivity, checked)
        }

        val tamperCb = AeroGlassUi.createGlassCheckBox(
            this,
            "Take a Break or Watcher is deleted, disabled, reset, or accessibility is turned off",
            Prefs.isAlertTamperEnabled(this),
        ) { checked ->
            Prefs.setAlertTamperEnabled(this@SmsAlertsActivity, checked)
            WatcherMessages.syncConfig(this@SmsAlertsActivity)
        }

        val dayUnlockCb = AeroGlassUi.createGlassCheckBox(
            this,
            "PIN is entered to unlock a blocked app",
            Prefs.isAlertDayUnlockEnabled(this),
        ) { checked ->
            Prefs.setAlertDayUnlockEnabled(this@SmsAlertsActivity, checked)
        }

        val timeChangeCb = AeroGlassUi.createGlassCheckBox(
            this,
            "Device date, time, or time zone is changed",
            Prefs.isAlertTimeChangeEnabled(this),
        ) { checked ->
            Prefs.setAlertTimeChangeEnabled(this@SmsAlertsActivity, checked)
        }

        val dailyStatusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dailyStatusCb = AeroGlassUi.createGlassCheckBox(
            this,
            "Once-a-day status check",
            Prefs.isDailyStatusEnabled(this),
        ) { checked ->
            Prefs.setDailyStatusEnabled(this@SmsAlertsActivity, checked)
            DailyStatusWorker.syncSchedule(this@SmsAlertsActivity)
            refreshDailyTimeUi()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val dailyStatusHelpBtn = AeroGlassUi.createHelpIconButton(
            this,
            "About once-a-day status check",
        ) {
            showDailyStatusHelpDialog()
        }

        dailyStatusRow.addView(dailyStatusCb)
        dailyStatusRow.addView(dailyStatusHelpBtn)

        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(28f), dp(6f), 0, dp(4f))
        }

        dailyTimeLabel = TextView(this).apply {
            textSize = 14.5f
            typeface = AeroGlassUi.minimalistFont(light = false)
            setTextColor(AeroGlassUi.TEXT_SECONDARY)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        changeTimeBtn = AeroGlassUi.createCompactGlassButton(
            this,
            "Change Time",
            AeroGlassUi.GlassTone.LIQUID_CLEAR,
        ) {
            showTimePicker()
        }

        timeRow.addView(dailyTimeLabel)
        timeRow.addView(changeTimeBtn)

        val weeklySummaryCb = AeroGlassUi.createGlassCheckBox(
            this,
            "Weekly screen-time summary (daily average & top 5 apps)",
            Prefs.isWeeklySummaryEnabled(this),
        ) { checked ->
            Prefs.setWeeklySummaryEnabled(this@SmsAlertsActivity, checked)
            WeeklySummaryWorker.syncSchedule(this@SmsAlertsActivity)
            refreshWeeklyScheduleUi()
        }

        val weeklyScheduleBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28f), dp(4f), 0, dp(4f))
        }

        weeklyScheduleLabel = TextView(this).apply {
            textSize = 14.5f
            typeface = AeroGlassUi.minimalistFont(light = false)
            setTextColor(AeroGlassUi.TEXT_SECONDARY)
            setPadding(0, 0, 0, dp(6f))
        }

        val weeklyButtonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        changeWeeklyDayBtn = AeroGlassUi.createCompactGlassButton(
            this,
            "Change Day",
            AeroGlassUi.GlassTone.LIQUID_CLEAR,
        ) {
            showWeeklyDayPicker()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8f)
        }

        changeWeeklyTimeBtn = AeroGlassUi.createCompactGlassButton(
            this,
            "Change Time",
            AeroGlassUi.GlassTone.LIQUID_CLEAR,
        ) {
            showWeeklyTimePicker()
        }

        weeklyButtonsRow.addView(changeWeeklyDayBtn)
        weeklyButtonsRow.addView(changeWeeklyTimeBtn)
        weeklyScheduleBlock.addView(weeklyScheduleLabel)
        weeklyScheduleBlock.addView(weeklyButtonsRow)

        togglesCard.addView(togglesHeader)
        togglesCard.addView(newAppCb)
        togglesCard.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 3f))
        togglesCard.addView(tamperCb)
        togglesCard.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 3f))
        togglesCard.addView(dayUnlockCb)
        togglesCard.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 3f))
        togglesCard.addView(timeChangeCb)
        togglesCard.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 3f))
        togglesCard.addView(dailyStatusRow)
        togglesCard.addView(timeRow)
        togglesCard.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 3f))
        togglesCard.addView(weeklySummaryCb)
        togglesCard.addView(weeklyScheduleBlock)

        // Card 3: SMS Status
        val statusCard = AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val statusHeader = AeroGlassUi.createSectionTitle(this, "SMS status")

        statusView = TextView(this).apply {
            textSize = 14f
            typeface = AeroGlassUi.minimalistFont(light = false)
            setLineSpacing(AeroGlassUi.dpF(this@SmsAlertsActivity, 2.5f), 1f)
            setTextColor(AeroGlassUi.TEXT_SECONDARY)
        }

        statusCard.addView(statusHeader)
        statusCard.addView(statusView)

        column.addView(menuBackButton())
        column.addView(title)
        column.addView(intro)
        column.addView(phoneCard)
        column.addView(togglesCard)
        column.addView(statusCard)

        setContentView(AeroGlassUi.wrapScrollableScreen(this, column))

        refreshDailyTimeUi()
        refreshWeeklyScheduleUi()
        refreshStatus()
    }

    @Deprecated("Use the activity result API when the UI is rewritten.")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != SMS_REQUEST) return
        if (SmsVerification.hasSendSmsPermission(this)) {
            toast(
                if (SmsVerification.hasReceiveSmsPermission(this)) {
                    "SMS permissions granted"
                } else {
                    "Send SMS granted (manual verification available)"
                },
            )
            SmsAlerts.processQueue(this)
        } else {
            showSmsRestrictedHelp()
        }
        refreshStatus()
    }

    private fun requestSmsPermissions() {
        val missing = buildList {
            if (!SmsVerification.hasSendSmsPermission(this@SmsAlertsActivity)) {
                add(Manifest.permission.SEND_SMS)
            }
            if (!SmsVerification.hasReceiveSmsPermission(this@SmsAlertsActivity)) {
                add(Manifest.permission.RECEIVE_SMS)
            }
        }
        if (missing.isEmpty()) return
        requestPermissions(missing.toTypedArray(), SMS_REQUEST)
    }

    private fun sendVerificationInvite() {
        val raw = phoneInput.text?.toString().orEmpty().trim()
        if (raw.isEmpty()) {
            if (Prefs.isValidPhoneNumber(Prefs.getSmsPhoneNumber(this))) {
                clearSavedPhoneNumber()
            } else {
                toast("Enter a phone number to send a verification invite")
            }
            return
        }
        val normalized = Prefs.normalizePhoneNumber(raw)
        if (!Prefs.isValidPhoneNumber(normalized)) {
            toast("Enter a valid phone number (digits, optional leading +)")
            return
        }
        if (SmsVerification.isAlreadyVerifiedNumber(this, normalized)) {
            phoneInput.setText(normalized)
            toast("This phone number is already verified and active")
            return
        }
        if (!SmsVerification.hasSendSmsPermission(this)) {
            requestSmsPermissions()
            return
        }
        phoneInput.setText(normalized)
        triggerInviteSend(normalized)
    }

    private fun triggerInviteSend(normalizedNumber: String) {
        when (val result = SmsVerification.sendInvite(this, normalizedNumber)) {
            is SmsVerification.SendInviteResult.Sent -> {
                verifyCodeInput.setText("")
                toast(
                    "Invite sent to ${result.phoneNumber}. Enter the 6-digit code or have them reply with it.",
                )
            }
            is SmsVerification.SendInviteResult.RateLimited -> {
                toast(result.decision.reason ?: "Please wait before sending another invite")
            }
            is SmsVerification.SendInviteResult.Error -> {
                toast(result.message)
            }
        }
        refreshStatus()
    }

    private fun verifyEnteredCode() {
        val entered = verifyCodeInput.text?.toString().orEmpty().trim()
        if (entered.isEmpty()) {
            toast("Enter the 6-digit verification code")
            return
        }
        when (val result = SmsVerification.verifyCodeManually(this, entered)) {
            is SmsVerification.VerifyResult.Verified -> {
                phoneInput.setText(result.phoneNumber)
                verifyCodeInput.setText("")
                toast("Phone number verified and synced to Watcher!")
            }
            is SmsVerification.VerifyResult.WrongCode -> {
                toast("Incorrect code (${result.attemptsLeft} attempt(s) left)")
            }
            is SmsVerification.VerifyResult.Expired -> {
                verifyCodeInput.setText("")
                toast("Verification code expired. Send a new invite to try again.")
            }
            is SmsVerification.VerifyResult.TooManyWrongAttempts -> {
                verifyCodeInput.setText("")
                toast("Too many incorrect guesses. Send a new invite to try again.")
            }
            is SmsVerification.VerifyResult.NoPending -> {
                toast("No pending verification. Send an invite first.")
            }
        }
        refreshStatus()
    }

    private fun clearSavedPhoneNumber() {
        SmsVerification.cancelPending(this)
        Prefs.setSmsPhoneNumber(this, "")
        phoneInput.setText("")
        verifyCodeInput.setText("")
        SmsAlerts.clearQueue(this)
        WatcherMessages.syncConfig(this)
        DailyStatusWorker.syncSchedule(this)
        WeeklySummaryWorker.syncSchedule(this)
        toast("Phone number cleared; SMS alerts disabled")
        refreshStatus()
    }

    private fun sendTestSms() {
        val number = Prefs.getSmsPhoneNumber(this)
        if (!Prefs.isValidPhoneNumber(number)) {
            toast("Verify and save a phone number first")
            return
        }
        if (!SmsVerification.hasSendSmsPermission(this)) {
            requestSmsPermissions()
            return
        }
        val error = SmsAlerts.enqueue(
            this,
            "Take a Break test message: SMS alerts are working.",
            bypassDedupe = true,
        )
        if (error == null) {
            toast(
                if (SmsAlerts.isAirplaneModeOn(this)) {
                    "Airplane mode is on; test SMS queued for retry"
                } else {
                    "Test SMS queued to $number"
                },
            )
        } else {
            toast("Could not send: $error")
        }
        refreshStatus()
    }

    private fun showDailyStatusHelpDialog() {
        showManagedDialog(
            AeroGlassUi.createGlassDialog(
                context = this,
                title = getString(R.string.daily_status_help_title),
                message = getString(R.string.daily_status_help_body),
                positiveText = "Got It",
                onPositive = { it.dismiss() },
            ),
        )
    }

    private fun showTimePicker() {
        val hour = Prefs.getDailyStatusHour(this)
        val minute = Prefs.getDailyStatusMinute(this)
        val is24Hour = DateFormat.is24HourFormat(this)
        showManagedDialog(
            AeroGlassUi.createGlassTimePickerDialog(
                context = this,
                title = "Daily Status Time",
                initialHour = hour,
                initialMinute = minute,
                is24Hour = is24Hour,
            ) { selectedHour, selectedMinute ->
                Prefs.setDailyStatusTime(this, selectedHour, selectedMinute)
                DailyStatusWorker.syncSchedule(this)
                refreshDailyTimeUi()
                toast("Daily status time set to ${formatTime(selectedHour, selectedMinute)}")
            },
        )
    }

    private fun showWeeklyDayPicker() {
        val currentDay = Prefs.getWeeklySummaryDayOfWeek(this)
        showManagedDialog(
            AeroGlassUi.createGlassDayOfWeekDialog(
                context = this,
                title = "Weekly Summary Day",
                selectedIsoDay = currentDay,
            ) { selectedIsoDay ->
                Prefs.setWeeklySummaryDayOfWeek(this, selectedIsoDay)
                WeeklySummaryWorker.syncSchedule(this)
                refreshWeeklyScheduleUi()
                val dayName = WeeklySummaryWorker.dayName(DayOfWeek.of(selectedIsoDay))
                toast("Weekly summary day set to $dayName")
            },
        )
    }

    private fun showWeeklyTimePicker() {
        val hour = Prefs.getWeeklySummaryHour(this)
        val minute = Prefs.getWeeklySummaryMinute(this)
        val is24Hour = DateFormat.is24HourFormat(this)
        showManagedDialog(
            AeroGlassUi.createGlassTimePickerDialog(
                context = this,
                title = "Weekly Summary Time",
                initialHour = hour,
                initialMinute = minute,
                is24Hour = is24Hour,
            ) { selectedHour, selectedMinute ->
                Prefs.setWeeklySummaryTime(this, selectedHour, selectedMinute)
                WeeklySummaryWorker.syncSchedule(this)
                refreshWeeklyScheduleUi()
                toast("Weekly summary time set to ${formatTime(selectedHour, selectedMinute)}")
            },
        )
    }

    private fun refreshDailyTimeUi() {
        if (!::dailyTimeLabel.isInitialized) return
        val enabled = Prefs.isDailyStatusEnabled(this)
        val hour = Prefs.getDailyStatusHour(this)
        val minute = Prefs.getDailyStatusMinute(this)
        dailyTimeLabel.text = getString(R.string.daily_status_scheduled_time, formatTime(hour, minute))
        changeTimeBtn.isEnabled = enabled
    }

    private fun refreshWeeklyScheduleUi() {
        if (!::weeklyScheduleLabel.isInitialized) return
        val enabled = Prefs.isWeeklySummaryEnabled(this)
        val day = DayOfWeek.of(Prefs.getWeeklySummaryDayOfWeek(this))
        val hour = Prefs.getWeeklySummaryHour(this)
        val minute = Prefs.getWeeklySummaryMinute(this)
        weeklyScheduleLabel.text = getString(
            R.string.weekly_summary_scheduled,
            WeeklySummaryWorker.dayName(day),
            formatTime(hour, minute),
        )
        changeWeeklyDayBtn.isEnabled = enabled
        changeWeeklyTimeBtn.isEnabled = enabled
    }

    private fun formatTime(hour: Int, minute: Int): String {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
        }
        return DateFormat.getTimeFormat(this).format(cal.time)
    }

    private fun refreshStatus() {
        if (!::statusView.isInitialized) return
        val hasSend = SmsVerification.hasSendSmsPermission(this)
        val hasReceive = SmsVerification.hasReceiveSmsPermission(this)
        val savedNumber = Prefs.getSmsPhoneNumber(this)
        val hasNumber = Prefs.isValidPhoneNumber(savedNumber)
        val pending = SmsVerification.getPending(this)
        val rateLimit = SmsVerification.getSendRateLimit(this)

        verifiedStatusView.text = if (hasNumber) {
            "Verified number: $savedNumber"
        } else {
            "No verified number yet. Enter a number below to send a verification invite."
        }
        verifiedStatusView.setTextColor(
            if (hasNumber) AeroGlassUi.ACCENT_SKY else AeroGlassUi.TEXT_SECONDARY,
        )

        clearNumberBtn.visibility = if (hasNumber) View.VISIBLE else View.GONE
        sendInviteBtn.isEnabled = rateLimit.allowed

        if (pending != null) {
            pendingPanel.visibility = View.VISIBLE
            val autoNote = if (hasReceive) {
                "Ask them to share the 6-digit code with you, or reply to the text with the code to verify automatically."
            } else {
                "Ask them to share the 6-digit code with you to enter below (grant SMS receive permission for automatic reply verification)."
            }
            pendingInfoView.text = "Invite sent to ${pending.phoneNumber}. $autoNote"
            resendInviteBtn.isEnabled = rateLimit.allowed
        } else {
            pendingPanel.visibility = View.GONE
        }

        if (!rateLimit.allowed) {
            cooldownView.visibility = View.VISIBLE
            cooldownView.text = rateLimit.reason.orEmpty()
            scheduleCooldownTicker(if (rateLimit.isLongCooldown) 15_000L else 1_000L)
        } else {
            stopCooldownTicker()
            if (rateLimit.attemptsRemaining < SmsVerification.MAX_SENDS_BEFORE_COOLDOWN) {
                cooldownView.visibility = View.VISIBLE
                cooldownView.text =
                    "Invite attempts remaining before cooldown: ${rateLimit.attemptsRemaining} of ${SmsVerification.MAX_SENDS_BEFORE_COOLDOWN}"
            } else {
                cooldownView.visibility = View.GONE
            }
        }

        restrictedBtn.visibility = if (hasSend) View.GONE else View.VISIBLE
        permBtn.text = when {
            hasSend && hasReceive -> "SMS Permissions: Granted"
            hasSend -> "Enable Auto-Verify SMS Replies"
            else -> "Grant SMS Permissions"
        }
        permBtn.isEnabled = !(hasSend && hasReceive)
        testBtn.isEnabled = hasNumber
        statusView.text = SmsAlerts.statusSummary(this)
    }

    private fun scheduleCooldownTicker(delayMs: Long) {
        stopCooldownTicker()
        val tick = Runnable { refreshStatus() }
        cooldownTicker = tick
        mainHandler.postDelayed(tick, delayMs)
    }

    private fun stopCooldownTicker() {
        cooldownTicker?.let { mainHandler.removeCallbacks(it) }
        cooldownTicker = null
    }

    private fun openAppsSettings() {
        val allAppsIntent = Intent(Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS)
        val appsIntent = Intent(Settings.ACTION_APPLICATION_SETTINGS)
        try {
            startActivity(allAppsIntent)
            toast("Tap Take a Break, then tap ⋮ menu (or scroll down) and enable 'Allow restricted settings'")
        } catch (_: Exception) {
            try {
                startActivity(appsIntent)
                toast("Open All apps → Take a Break, then tap ⋮ menu and enable 'Allow restricted settings'")
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }
    }

    private fun showSmsRestrictedHelp() {
        showManagedDialog(
            AeroGlassUi.createGlassDialog(
                context = this,
                title = "SMS Permission Blocked?",
                message = "On Android 13+ and GrapheneOS, Android hides \"Allow restricted settings\" if App Info is opened directly. You must open it from Settings → Apps → All apps:\n\n" +
                    "1. Tap Open Apps Settings below (or go to Settings → Apps → See all apps) and select Take a Break.\n\n" +
                    "2. Tap the ⋮ menu in the top-right corner (or scroll down) and enable Allow restricted settings.\n\n" +
                    "3. Return here and tap Grant SMS Permissions (or enable SMS under Permissions → SMS).",
                positiveText = "Open Apps Settings",
                onPositive = { dlg ->
                    dlg.dismiss()
                    openAppsSettings()
                },
                negativeText = "Close",
                onNegative = { it.dismiss() },
            ),
        )
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val SMS_REQUEST = 2001
    }
}
