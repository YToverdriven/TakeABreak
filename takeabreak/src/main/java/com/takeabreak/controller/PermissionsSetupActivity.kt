package com.takeabreak.controller

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.time.DayOfWeek
import java.util.Calendar

/**
 * Guided setup wizard for Take a Break.
 *
 * First-time setup ([EXTRA_FIRST_SETUP] = true) walks through Screens 1–9:
 *   1. Welcome
 *   2. Enable Accessibility Service
 *   3. Enable Restricted Settings (shown if Accessibility was not enabled on return from Screen 2)
 *   4. Enable SMS Permission & optional verified alert phone number
 *   5. Check / Set Up Take a Break Watcher (mandatory; bypasses to "already set up" if ready)
 *   6. Set a PIN
 *   7. Set Up App Blocking
 *   8. Set Up Time Limits
 *   9. All Done / Setup Review
 *
 * Post-setup revisits from the home screen ([EXTRA_FIRST_SETUP] = false) walk through
 * Screens 2–5 only and disallow changing the alert phone number without the PIN.
 */
class PermissionsSetupActivity : Activity() {
    private var isFirstSetup = false
    private var currentStep = STEP_WELCOME
    private var awaitingAccessibilityReturn = false
    private var smsDeniedOnce = false

    // Screen 4 draft state (preserved across orientation changes)
    private var selectedCountryIndex = 0
    private var phoneDraft = ""

    // Screen 5 Watcher check state
    private var watcherProbePending = false
    private var watcherInitialProbeDone = false
    private var watcherAlreadySetUpOnArrival = false
    private var watcherSetupConfirmed = false

    // Screen 6 PIN draft state (preserved across orientation changes)
    private var pinDraft = ""
    private var pinConfirmDraft = ""

    // Screen 7 app blocking draft state
    private val selectedLockedPackages = mutableSetOf<String>()
    private var lockedPackagesLoaded = false

    // Active dialog management
    private var activeDialog: Dialog? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var watcherProbeTimeoutRunnable: Runnable? = null
    private var smsCooldownTicker: Runnable? = null

    // View references updated dynamically
    private var step2AccBtn: Button? = null
    private var step2NextBtn: Button? = null
    private var step3AccBtn: Button? = null
    private var step3NextBtn: Button? = null
    private var step4SmsBtn: Button? = null
    private var step4RestrictedBtn: Button? = null
    private var step4NextBtn: Button? = null
    private var step4PhoneInput: EditText? = null
    private var step4VerifiedStatus: TextView? = null
    private var step4SendInviteBtn: Button? = null
    private var step4PendingPanel: LinearLayout? = null
    private var step4PendingInfo: TextView? = null
    private var step4CodeInput: EditText? = null
    private var step4ResendBtn: Button? = null
    private var step4CooldownText: TextView? = null
    private var step4DailyTimeLabel: TextView? = null
    private var step4ChangeTimeBtn: Button? = null
    private var step4WeeklyScheduleLabel: TextView? = null
    private var step4WeeklyDayBtn: Button? = null
    private var step4WeeklyTimeBtn: Button? = null
    private var step6PinInput: EditText? = null
    private var step6ConfirmInput: EditText? = null
    private var step7ActionBtn: Button? = null
    private var step8Container: LinearLayout? = null
    private var step8ActionBtn: Button? = null

    private val watcherSetupReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (currentStep != STEP_WATCHER) return
            val setupComplete = intent?.getBooleanExtra(PeerLink.EXTRA_SETUP_COMPLETE, false) == true
            handleWatcherProbeResult(setupComplete)
        }
    }

    private val smsVerificationReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (currentStep != STEP_SMS) return
            val verified = intent?.getStringExtra(SmsVerification.EXTRA_VERIFIED_NUMBER)
            val auto = intent?.getBooleanExtra(SmsVerification.EXTRA_AUTO_VERIFIED, false) == true
            if (!verified.isNullOrEmpty()) {
                step4CodeInput?.setText("")
                if (auto) {
                    toast("Phone number $verified verified automatically via SMS reply!")
                }
            }
            refreshStep4Ui()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isFirstSetup = intent.getBooleanExtra(EXTRA_FIRST_SETUP, false)

        if (savedInstanceState != null) {
            currentStep = savedInstanceState.getInt(STATE_STEP, initialStep())
            awaitingAccessibilityReturn = savedInstanceState.getBoolean(STATE_AWAITING_ACC, false)
            smsDeniedOnce = savedInstanceState.getBoolean(STATE_SMS_DENIED, false)
            selectedCountryIndex = savedInstanceState.getInt(STATE_COUNTRY_INDEX, 0)
            phoneDraft = savedInstanceState.getString(STATE_PHONE_DRAFT, "")
            watcherInitialProbeDone = savedInstanceState.getBoolean(STATE_WATCHER_PROBE_DONE, false)
            watcherAlreadySetUpOnArrival = savedInstanceState.getBoolean(STATE_WATCHER_ALREADY_SETUP, false)
            watcherSetupConfirmed = savedInstanceState.getBoolean(STATE_WATCHER_CONFIRMED, false)
            pinDraft = savedInstanceState.getString(STATE_PIN_DRAFT, "")
            pinConfirmDraft = savedInstanceState.getString(STATE_PIN_CONFIRM_DRAFT, "")
            val savedLocked = savedInstanceState.getStringArrayList(STATE_LOCKED_PKGS)
            if (savedLocked != null) {
                selectedLockedPackages.clear()
                selectedLockedPackages.addAll(savedLocked)
                lockedPackagesLoaded = true
            }
        } else {
            currentStep = initialStep()
            if (isFirstSetup) {
                Prefs.setSetupInProgress(this, inProgress = true)
                preloadPhoneFromPrefs()
            }
        }

        renderStep()
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            watcherSetupReceiver,
            IntentFilter(PeerLink.ACTION_WATCHER_SETUP_UPDATED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this,
            smsVerificationReceiver,
            IntentFilter(SmsVerification.ACTION_VERIFICATION_UPDATED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStop() {
        cancelWatcherProbeTimeout()
        stopSmsCooldownTicker()
        try {
            unregisterReceiver(watcherSetupReceiver)
        } catch (_: Exception) {
        }
        try {
            unregisterReceiver(smsVerificationReceiver)
        } catch (_: Exception) {
        }
        if (!isChangingConfigurations) {
            dismissActiveDialog()
        }
        super.onStop()
    }

    override fun onDestroy() {
        cancelWatcherProbeTimeout()
        stopSmsCooldownTicker()
        dismissActiveDialog()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        captureDraftInputs()
        outState.putInt(STATE_STEP, currentStep)
        outState.putBoolean(STATE_AWAITING_ACC, awaitingAccessibilityReturn)
        outState.putBoolean(STATE_SMS_DENIED, smsDeniedOnce)
        outState.putInt(STATE_COUNTRY_INDEX, selectedCountryIndex)
        outState.putString(STATE_PHONE_DRAFT, phoneDraft)
        outState.putBoolean(STATE_WATCHER_PROBE_DONE, watcherInitialProbeDone)
        outState.putBoolean(STATE_WATCHER_ALREADY_SETUP, watcherAlreadySetUpOnArrival)
        outState.putBoolean(STATE_WATCHER_CONFIRMED, watcherSetupConfirmed)
        outState.putString(STATE_PIN_DRAFT, pinDraft)
        outState.putString(STATE_PIN_CONFIRM_DRAFT, pinConfirmDraft)
        if (lockedPackagesLoaded) {
            outState.putStringArrayList(STATE_LOCKED_PKGS, ArrayList(selectedLockedPackages))
        }
    }

    override fun onResume() {
        super.onResume()
        noteControllerVisible()
        PeerLink.checkAccessibility(this, "setup")

        when (currentStep) {
            STEP_ACCESSIBILITY -> {
                if (awaitingAccessibilityReturn) {
                    awaitingAccessibilityReturn = false
                    if (isAccessibilityEnabled(this)) {
                        goToStep(STEP_SMS)
                    } else {
                        goToStep(STEP_RESTRICTED_SETTINGS)
                    }
                    return
                }
                refreshStep2Ui()
            }
            STEP_RESTRICTED_SETTINGS -> refreshStep3Ui()
            STEP_SMS -> refreshStep4Ui()
            STEP_WATCHER -> startWatcherCheck()
            STEP_TIME_LIMITS -> refreshStep8List()
            STEP_COMPLETE -> renderStep9Complete()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (currentStep == STEP_COMPLETE) {
            goToStep(STEP_TIME_LIMITS)
            return
        }
        if (currentStep == STEP_TIME_LIMITS) {
            goToStep(STEP_APP_BLOCKING)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    @Deprecated("Use the activity result API when the UI is rewritten.")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != SMS_REQUEST) return
        if (hasSmsPermission()) {
            toast(
                if (SmsVerification.hasReceiveSmsPermission(this)) {
                    "SMS permissions granted"
                } else {
                    "Send SMS granted (manual code verification available)"
                },
            )
            SmsAlerts.processQueue(this)
        } else {
            smsDeniedOnce = true
            showRestrictedSettingsDialog(forSms = true)
        }
        if (currentStep == STEP_SMS) {
            refreshStep4Ui()
        }
    }

    private fun initialStep(): Int {
        if (!isFirstSetup) return STEP_ACCESSIBILITY
        if (Prefs.isPinSet(this) && Prefs.isSetupInProgress(this)) {
            val saved = Prefs.getSetupStep(this)
            return when (saved) {
                STEP_COMPLETE -> STEP_COMPLETE
                STEP_TIME_LIMITS -> STEP_TIME_LIMITS
                else -> STEP_APP_BLOCKING
            }
        }
        if (Prefs.isSetupInProgress(this)) {
            val saved = Prefs.getSetupStep(this)
            if (saved in STEP_WELCOME..STEP_PIN) {
                return saved
            }
        }
        return STEP_WELCOME
    }

    private fun preloadPhoneFromPrefs() {
        val existing = Prefs.getSmsPhoneNumber(this)
        if (existing.isEmpty()) return
        val matchedIndex = COUNTRY_CODES.indexOfFirst { entry ->
            entry.prefix.isNotEmpty() && existing.startsWith(entry.prefix)
        }
        if (matchedIndex >= 0) {
            selectedCountryIndex = matchedIndex
            val digits = existing.removePrefix(COUNTRY_CODES[matchedIndex].prefix).filter { it.isDigit() }
            phoneDraft = formatPhoneWithDashes(digits)
        } else {
            selectedCountryIndex = COUNTRY_CODES.lastIndex
            phoneDraft = existing
        }
    }

    private fun captureDraftInputs() {
        step4PhoneInput?.let { phoneDraft = it.text?.toString().orEmpty() }
        step6PinInput?.let { pinDraft = it.text?.toString().orEmpty() }
        step6ConfirmInput?.let { pinConfirmDraft = it.text?.toString().orEmpty() }
    }

    private fun goToStep(step: Int) {
        captureDraftInputs()
        cancelWatcherProbeTimeout()
        stopSmsCooldownTicker()
        if (step == STEP_WATCHER && currentStep != STEP_WATCHER) {
            watcherProbePending = false
            watcherInitialProbeDone = false
            watcherAlreadySetUpOnArrival = false
            watcherSetupConfirmed = false
        }
        currentStep = step
        if (isFirstSetup) {
            Prefs.setSetupStep(this, step)
        }
        renderStep()
        if (step == STEP_WATCHER) {
            startWatcherCheck()
        }
    }

    private fun clearViewRefs() {
        step2AccBtn = null
        step2NextBtn = null
        step3AccBtn = null
        step3NextBtn = null
        step4SmsBtn = null
        step4RestrictedBtn = null
        step4NextBtn = null
        step4PhoneInput = null
        step4VerifiedStatus = null
        step4SendInviteBtn = null
        step4PendingPanel = null
        step4PendingInfo = null
        step4CodeInput = null
        step4ResendBtn = null
        step4CooldownText = null
        step4DailyTimeLabel = null
        step4ChangeTimeBtn = null
        step4WeeklyScheduleLabel = null
        step4WeeklyDayBtn = null
        step4WeeklyTimeBtn = null
        step6PinInput = null
        step6ConfirmInput = null
        step7ActionBtn = null
        step8Container = null
        step8ActionBtn = null
    }

    private fun renderStep() {
        clearViewRefs()
        when (currentStep) {
            STEP_WELCOME -> renderStep1Welcome()
            STEP_ACCESSIBILITY -> renderStep2Accessibility()
            STEP_RESTRICTED_SETTINGS -> renderStep3RestrictedSettings()
            STEP_SMS -> renderStep4Sms()
            STEP_WATCHER -> renderStep5Watcher()
            STEP_PIN -> renderStep6Pin()
            STEP_APP_BLOCKING -> renderStep7AppBlocking()
            STEP_TIME_LIMITS -> renderStep8TimeLimits()
            STEP_COMPLETE -> renderStep9Complete()
        }
    }

    // ---- Screen 1: Welcome ----

    private fun renderStep1Welcome() {
        val dp = { value: Float -> AeroGlassUi.dp(this, value) }
        val column = baseColumn().apply {
            gravity = Gravity.CENTER
        }
        column.addView(AeroGlassUi.createTitle(this, "Welcome to Take a Break", sizeSp = 32f, centered = true))
        column.addView(
            TakeABreakWindowView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(248f), dp(192f)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = dp(8f)
                    bottomMargin = dp(16f)
                }
            },
        )
        val infoCard = AeroGlassUi.createGlassCard(this, cornerDp = 24f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(16f)
            }
            addView(
                AeroGlassUi.createBodyText(
                    this@PermissionsSetupActivity,
                    "Take a Break is an accountability application for those who want to spend less time on their phones.",
                    centered = true,
                ).apply {
                    setPadding(0, dp(2f), 0, dp(2f))
                },
            )
        }
        column.addView(infoCard)
        column.addView(
            primaryButton("Begin Setup", AeroGlassUi.GlassTone.LIQUID_SKY) {
                goToStep(STEP_ACCESSIBILITY)
            },
        )
        setScrollContent(column)
    }

    // ---- Screen 2: Enable Accessibility Service ----

    private fun renderStep2Accessibility() {
        val column = baseColumn()
        if (!isFirstSetup) {
            column.addView(menuBackButton())
        }
        column.addView(headingView("Enable Accessibility Service"))
        column.addView(
            infoCard(
                "Accessibility Service allows Take a Break to monitor usage and manage time- or PIN-related restrictions. Take a Break does not connect to the internet or share your information beyond what you allow.",
            ),
        )

        val accBtn = primaryButton("Enable Accessibility Service") {
            showAccessibilityExplanationDialog()
        }
        val nextBtn = primaryButton("Next", AeroGlassUi.GlassTone.LIQUID_SKY) {
            goToStep(STEP_SMS)
        }

        step2AccBtn = accBtn
        step2NextBtn = nextBtn
        column.addView(accBtn)
        column.addView(nextBtn)

        setScrollContent(column)
        refreshStep2Ui()
    }

    private fun refreshStep2Ui() {
        val enabled = isAccessibilityEnabled(this)
        step2AccBtn?.apply {
            isEnabled = !enabled
            text = if (enabled) "Accessibility Service Enabled" else "Enable Accessibility Service"
        }
        step2NextBtn?.visibility = if (enabled) View.VISIBLE else View.GONE
    }

    private fun showAccessibilityExplanationDialog() {
        showManagedDialog(
            AeroGlassUi.createGlassDialog(
                context = this,
                title = "Enable Accessibility Service",
                message = "The option to enable Accessibility Service may be greyed out if the app was downloaded from an unofficial source. Please try tapping the permission anyway. Dismiss any pop-up concerning restricted settings. You will then be able to enable restricted settings if required by your Android version.",
                positiveText = "I Understand",
                onPositive = { dlg ->
                    dlg.dismiss()
                    awaitingAccessibilityReturn = true
                    openAccessibilitySettings()
                },
                cancelable = true,
            ),
        )
    }

    // ---- Screen 3: Enable Restricted Settings ----

    private fun renderStep3RestrictedSettings() {
        val column = baseColumn()
        if (!isFirstSetup) {
            column.addView(menuBackButton())
        }
        column.addView(headingView("Continuing Permissions Setup"))
        column.addView(
            infoCard(
                "You are viewing this screen because Accessibility Service was not enabled. If Accessibility Service was blocked, enable restricted settings first, then try tapping Take a Break in Accessibility Settings again.",
            ),
        )

        val restrictedBtn = primaryButton("Restricted Settings", AeroGlassUi.GlassTone.LIQUID_FROST) {
            showRestrictedSettingsDialog(forSms = false)
        }
        val accBtn = primaryButton("Enable Accessibility Service") {
            openAccessibilitySettings()
        }
        val nextBtn = primaryButton("Next", AeroGlassUi.GlassTone.LIQUID_SKY) {
            goToStep(STEP_SMS)
        }

        step3AccBtn = accBtn
        step3NextBtn = nextBtn
        column.addView(restrictedBtn)
        column.addView(accBtn)
        column.addView(nextBtn)

        setScrollContent(column)
        refreshStep3Ui()
    }

    private fun refreshStep3Ui() {
        val enabled = isAccessibilityEnabled(this)
        step3AccBtn?.apply {
            isEnabled = !enabled
            text = if (enabled) "Accessibility Service Enabled" else "Enable Accessibility Service"
        }
        step3NextBtn?.isEnabled = enabled
    }

    // ---- Screen 4: Enable SMS Permission ----

    private fun renderStep4Sms() {
        val dp = { value: Float -> AeroGlassUi.dp(this, value) }
        val column = baseColumn()
        if (!isFirstSetup) {
            column.addView(menuBackButton())
        }
        column.addView(headingView("Set Up Text Message Alerts"))
        column.addView(
            infoCard("SMS permissions allow Take a Break to send alerts and automatically verify replies. Restricted settings may need to be enabled first."),
        )

        val smsBtn = primaryButton("Grant SMS Permissions") {
            requestStep4SmsPermissions()
        }
        val restrictedBtn = primaryButton("Restricted Settings", AeroGlassUi.GlassTone.LIQUID_FROST) {
            showRestrictedSettingsDialog(forSms = true)
        }

        step4SmsBtn = smsBtn
        step4RestrictedBtn = restrictedBtn
        column.addView(smsBtn)
        column.addView(restrictedBtn)

        if (isFirstSetup) {
            val phoneCard = AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(12f)
                    bottomMargin = dp(10f)
                }
            }

            val phoneLabel = AeroGlassUi.createSectionTitle(this, "Enter Phone Number (Optional)")
            val verifiedStatus = AeroGlassUi.createCaptionText(this, "").apply {
                setPadding(0, 0, 0, dp(6f))
            }
            step4VerifiedStatus = verifiedStatus

            val phoneRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(4f)
                }
            }

            val countrySpinner = AeroGlassUi.createGlassSpinner(
                context = this,
                items = COUNTRY_CODES.map { it.label },
                selectedIndex = selectedCountryIndex,
            ) { position ->
                selectedCountryIndex = position
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = dp(8f)
                }
            }

            val phoneInput = AeroGlassUi.createGlassInput(
                this,
                "555-123-4567",
                InputType.TYPE_CLASS_PHONE,
            ).apply {
                setText(phoneDraft)
                setSelection(text?.length ?: 0)
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                )
                addTextChangedListener(
                    PhoneDashTextWatcher(
                        editText = this,
                        useDashFormatting = { COUNTRY_CODES[selectedCountryIndex].prefix.isNotEmpty() },
                    ),
                )
            }
            step4PhoneInput = phoneInput

            val sendInviteBtn = primaryButton(
                "Send Verification Invite",
                AeroGlassUi.GlassTone.LIQUID_CLEAR,
            ) {
                sendStep4VerificationInvite()
            }
            step4SendInviteBtn = sendInviteBtn

            // Inline Pending Verification Panel
            val pendingPanel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                setPadding(0, dp(4f), 0, dp(4f))
            }
            pendingPanel.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 6f))
            pendingPanel.addView(AeroGlassUi.createSectionTitle(this, "Verify phone number"))

            val pendingInfo = AeroGlassUi.createCaptionText(this, "").apply {
                setPadding(0, 0, 0, dp(8f))
            }
            val codeInput = AeroGlassUi.createGlassInput(
                this,
                "Enter 6-digit code",
                InputType.TYPE_CLASS_NUMBER,
            ).apply {
                filters = arrayOf(InputFilter.LengthFilter(8))
            }
            val verifyBtn = primaryButton("Verify Code", AeroGlassUi.GlassTone.LIQUID_SKY) {
                verifyStep4Code()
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
            val resendBtn = AeroGlassUi.createCompactGlassButton(
                this,
                "Resend Invite",
                AeroGlassUi.GlassTone.LIQUID_CLEAR,
            ) {
                val pending = SmsVerification.getPending(this) ?: return@createCompactGlassButton
                triggerStep4InviteSend(pending.phoneNumber)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6f)
                }
            }
            val cancelBtn = AeroGlassUi.createCompactGlassButton(
                this,
                "Cancel",
                AeroGlassUi.GlassTone.LIQUID_FROST,
            ) {
                SmsVerification.cancelPending(this)
                codeInput.setText("")
                toast("Pending verification cancelled")
                refreshStep4Ui()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(6f)
                }
            }
            pendingActionRow.addView(resendBtn)
            pendingActionRow.addView(cancelBtn)

            pendingPanel.addView(pendingInfo)
            pendingPanel.addView(codeInput)
            pendingPanel.addView(verifyBtn)
            pendingPanel.addView(pendingActionRow)

            val cooldownText = AeroGlassUi.createCaptionText(this, "").apply {
                setPadding(dp(2f), dp(4f), dp(2f), dp(4f))
                visibility = View.GONE
            }

            step4PendingPanel = pendingPanel
            step4PendingInfo = pendingInfo
            step4CodeInput = codeInput
            step4ResendBtn = resendBtn
            step4CooldownText = cooldownText

            phoneRow.addView(countrySpinner)
            phoneRow.addView(phoneInput)
            phoneCard.addView(phoneLabel)
            phoneCard.addView(verifiedStatus)
            phoneCard.addView(phoneRow)
            phoneCard.addView(sendInviteBtn)
            phoneCard.addView(pendingPanel)
            phoneCard.addView(cooldownText)
            column.addView(phoneCard)

            val togglesCard = AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = dp(10f)
                }
            }

            val togglesHeader = AeroGlassUi.createSectionTitle(this, "Send an SMS when:")

            val newAppCb = AeroGlassUi.createGlassCheckBox(
                this,
                "A new app is installed",
                Prefs.isAlertNewAppEnabled(this),
            ) { checked ->
                Prefs.setAlertNewAppEnabled(this@PermissionsSetupActivity, checked)
            }

            val tamperCb = AeroGlassUi.createGlassCheckBox(
                this,
                "Take a Break or Watcher is deleted, disabled, reset, or accessibility is turned off",
                Prefs.isAlertTamperEnabled(this),
            ) { checked ->
                Prefs.setAlertTamperEnabled(this@PermissionsSetupActivity, checked)
                WatcherMessages.syncConfig(this@PermissionsSetupActivity)
            }

            val dayUnlockCb = AeroGlassUi.createGlassCheckBox(
                this,
                "PIN is entered to unlock a blocked app",
                Prefs.isAlertDayUnlockEnabled(this),
            ) { checked ->
                Prefs.setAlertDayUnlockEnabled(this@PermissionsSetupActivity, checked)
            }

            val timeChangeCb = AeroGlassUi.createGlassCheckBox(
                this,
                "Device date, time, or time zone is changed",
                Prefs.isAlertTimeChangeEnabled(this),
            ) { checked ->
                Prefs.setAlertTimeChangeEnabled(this@PermissionsSetupActivity, checked)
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
                Prefs.setDailyStatusEnabled(this@PermissionsSetupActivity, checked)
                DailyStatusWorker.syncSchedule(this@PermissionsSetupActivity)
                refreshStep4DailyTimeUi()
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

            val dailyTimeLabel = TextView(this).apply {
                textSize = 14.5f
                typeface = AeroGlassUi.minimalistFont(light = false)
                setTextColor(AeroGlassUi.TEXT_SECONDARY)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val changeTimeBtn = AeroGlassUi.createCompactGlassButton(
                this,
                "Change Time",
                AeroGlassUi.GlassTone.LIQUID_CLEAR,
            ) {
                showStep4TimePicker()
            }

            step4DailyTimeLabel = dailyTimeLabel
            step4ChangeTimeBtn = changeTimeBtn
            timeRow.addView(dailyTimeLabel)
            timeRow.addView(changeTimeBtn)

            val weeklySummaryCb = AeroGlassUi.createGlassCheckBox(
                this,
                "Weekly screen-time summary (daily average & top 5 apps)",
                Prefs.isWeeklySummaryEnabled(this),
            ) { checked ->
                Prefs.setWeeklySummaryEnabled(this@PermissionsSetupActivity, checked)
                WeeklySummaryWorker.syncSchedule(this@PermissionsSetupActivity)
                refreshStep4WeeklyUi()
            }

            val weeklyScheduleBlock = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(28f), dp(4f), 0, dp(4f))
            }

            val weeklyScheduleLabel = TextView(this).apply {
                textSize = 14.5f
                typeface = AeroGlassUi.minimalistFont(light = false)
                setTextColor(AeroGlassUi.TEXT_SECONDARY)
                setPadding(0, 0, 0, dp(6f))
            }

            val weeklyButtonsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val weeklyDayBtn = AeroGlassUi.createCompactGlassButton(
                this,
                "Change Day",
                AeroGlassUi.GlassTone.LIQUID_CLEAR,
            ) {
                showStep4WeeklyDayPicker()
            }.apply {
                (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8f)
            }

            val weeklyTimeBtn = AeroGlassUi.createCompactGlassButton(
                this,
                "Change Time",
                AeroGlassUi.GlassTone.LIQUID_CLEAR,
            ) {
                showStep4WeeklyTimePicker()
            }

            step4WeeklyScheduleLabel = weeklyScheduleLabel
            step4WeeklyDayBtn = weeklyDayBtn
            step4WeeklyTimeBtn = weeklyTimeBtn
            weeklyButtonsRow.addView(weeklyDayBtn)
            weeklyButtonsRow.addView(weeklyTimeBtn)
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
            column.addView(togglesCard)
        } else {
            column.addView(
                AeroGlassUi.createGlassNotice(
                    this,
                    "Alert phone number and SMS alert settings require your PIN. Open PIN Settings → Text Message Alerts from the home screen to make changes.",
                    isWarning = false,
                ).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = dp(10f)
                        bottomMargin = dp(8f)
                    }
                },
            )
        }

        val nextBtn = primaryButton("Next", AeroGlassUi.GlassTone.LIQUID_SKY) {
            handleStep4Next()
        }
        step4NextBtn = nextBtn
        column.addView(nextBtn)

        setScrollContent(column)
        refreshStep4DailyTimeUi()
        refreshStep4WeeklyUi()
        refreshStep4Ui()
    }

    private fun requestStep4SmsPermissions() {
        val missing = buildList {
            if (!SmsVerification.hasSendSmsPermission(this@PermissionsSetupActivity)) {
                add(Manifest.permission.SEND_SMS)
            }
            if (!SmsVerification.hasReceiveSmsPermission(this@PermissionsSetupActivity)) {
                add(Manifest.permission.RECEIVE_SMS)
            }
        }
        if (missing.isEmpty()) return
        requestPermissions(missing.toTypedArray(), SMS_REQUEST)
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

    private fun refreshStep4DailyTimeUi() {
        val label = step4DailyTimeLabel ?: return
        val enabled = Prefs.isDailyStatusEnabled(this)
        val hour = Prefs.getDailyStatusHour(this)
        val minute = Prefs.getDailyStatusMinute(this)
        label.text = getString(R.string.daily_status_scheduled_time, formatTime(hour, minute))
        step4ChangeTimeBtn?.isEnabled = enabled
    }

    private fun refreshStep4WeeklyUi() {
        val label = step4WeeklyScheduleLabel ?: return
        val enabled = Prefs.isWeeklySummaryEnabled(this)
        val day = DayOfWeek.of(Prefs.getWeeklySummaryDayOfWeek(this))
        val hour = Prefs.getWeeklySummaryHour(this)
        val minute = Prefs.getWeeklySummaryMinute(this)
        label.text = getString(
            R.string.weekly_summary_scheduled,
            WeeklySummaryWorker.dayName(day),
            formatTime(hour, minute),
        )
        step4WeeklyDayBtn?.isEnabled = enabled
        step4WeeklyTimeBtn?.isEnabled = enabled
    }

    private fun showStep4TimePicker() {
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
                refreshStep4DailyTimeUi()
                toast("Daily status time set to ${formatTime(selectedHour, selectedMinute)}")
            },
        )
    }

    private fun showStep4WeeklyDayPicker() {
        val currentDay = Prefs.getWeeklySummaryDayOfWeek(this)
        showManagedDialog(
            AeroGlassUi.createGlassDayOfWeekDialog(
                context = this,
                title = "Weekly Summary Day",
                selectedIsoDay = currentDay,
            ) { selectedIsoDay ->
                Prefs.setWeeklySummaryDayOfWeek(this, selectedIsoDay)
                WeeklySummaryWorker.syncSchedule(this)
                refreshStep4WeeklyUi()
                val dayName = WeeklySummaryWorker.dayName(DayOfWeek.of(selectedIsoDay))
                toast("Weekly summary day set to $dayName")
            },
        )
    }

    private fun showStep4WeeklyTimePicker() {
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
                refreshStep4WeeklyUi()
                toast("Weekly summary time set to ${formatTime(selectedHour, selectedMinute)}")
            },
        )
    }

    private fun formatTime(hour: Int, minute: Int): String {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
        }
        return DateFormat.getTimeFormat(this).format(cal.time)
    }

    private fun refreshStep4Ui() {
        val hasSend = hasSmsPermission()
        val hasReceive = SmsVerification.hasReceiveSmsPermission(this)
        step4SmsBtn?.apply {
            isEnabled = !(hasSend && hasReceive)
            text = when {
                hasSend && hasReceive -> "SMS Permissions Granted"
                hasSend -> "Enable Auto-Verify SMS Replies"
                else -> "Grant SMS Permissions"
            }
        }
        step4RestrictedBtn?.visibility = if (!hasSend && smsDeniedOnce) View.VISIBLE else View.GONE
        step4NextBtn?.isEnabled = hasSend

        if (!isFirstSetup) return

        val savedNumber = Prefs.getSmsPhoneNumber(this)
        val hasVerified = Prefs.isValidPhoneNumber(savedNumber)
        val pending = SmsVerification.getPending(this)
        val rateLimit = SmsVerification.getSendRateLimit(this)

        step4VerifiedStatus?.apply {
            text = if (hasVerified) {
                "Verified number: $savedNumber"
            } else {
                "Optional — entering a number sends a welcoming invite with a 6-digit code to verify."
            }
            setTextColor(if (hasVerified) AeroGlassUi.ACCENT_SKY else AeroGlassUi.TEXT_SECONDARY)
        }

        step4SendInviteBtn?.isEnabled = hasSend && rateLimit.allowed

        if (pending != null) {
            step4PendingPanel?.visibility = View.VISIBLE
            val autoNote = if (hasReceive) {
                "Ask them to share the 6-digit code or reply to the text with the code to verify automatically."
            } else {
                "Ask them to share the 6-digit code to enter below."
            }
            step4PendingInfo?.text = "Invite sent to ${pending.phoneNumber}. $autoNote"
            step4ResendBtn?.isEnabled = hasSend && rateLimit.allowed
        } else {
            step4PendingPanel?.visibility = View.GONE
        }

        if (!rateLimit.allowed) {
            step4CooldownText?.visibility = View.VISIBLE
            step4CooldownText?.text = rateLimit.reason.orEmpty()
            scheduleSmsCooldownTicker(if (rateLimit.isLongCooldown) 15_000L else 1_000L)
        } else {
            stopSmsCooldownTicker()
            if (rateLimit.attemptsRemaining < SmsVerification.MAX_SENDS_BEFORE_COOLDOWN) {
                step4CooldownText?.visibility = View.VISIBLE
                step4CooldownText?.text =
                    "Invite attempts remaining before cooldown: ${rateLimit.attemptsRemaining} of ${SmsVerification.MAX_SENDS_BEFORE_COOLDOWN}"
            } else {
                step4CooldownText?.visibility = View.GONE
            }
        }
    }

    private fun scheduleSmsCooldownTicker(delayMs: Long) {
        stopSmsCooldownTicker()
        val tick = Runnable {
            if (currentStep == STEP_SMS) {
                refreshStep4Ui()
            }
        }
        smsCooldownTicker = tick
        mainHandler.postDelayed(tick, delayMs)
    }

    private fun stopSmsCooldownTicker() {
        smsCooldownTicker?.let { mainHandler.removeCallbacks(it) }
        smsCooldownTicker = null
    }

    /** Builds the normalized candidate phone number from Screen 4's country spinner & input, or "" if empty. */
    private fun buildStep4CandidateNumber(): String {
        val raw = step4PhoneInput?.text?.toString().orEmpty().trim()
        phoneDraft = raw
        if (raw.isEmpty()) return ""
        val prefix = COUNTRY_CODES[selectedCountryIndex.coerceIn(0, COUNTRY_CODES.lastIndex)].prefix
        val combined = if (prefix.isNotEmpty()) {
            val digits = raw.filter { it.isDigit() }
            if (digits.isEmpty()) "" else "$prefix$digits"
        } else {
            raw
        }
        return if (combined.isEmpty()) "" else Prefs.normalizePhoneNumber(combined)
    }

    private fun sendStep4VerificationInvite() {
        if (!hasSmsPermission()) {
            requestStep4SmsPermissions()
            return
        }
        val candidate = buildStep4CandidateNumber()
        if (candidate.isEmpty()) {
            toast("Enter a phone number first, or tap Next to skip")
            return
        }
        if (!Prefs.isValidPhoneNumber(candidate)) {
            toast("Enter a valid phone number (digits, optional leading +)")
            return
        }
        if (SmsVerification.isAlreadyVerifiedNumber(this, candidate)) {
            toast("This phone number is already verified")
            return
        }
        triggerStep4InviteSend(candidate)
    }

    private fun triggerStep4InviteSend(normalizedNumber: String) {
        when (val result = SmsVerification.sendInvite(this, normalizedNumber)) {
            is SmsVerification.SendInviteResult.Sent -> {
                step4CodeInput?.setText("")
                toast("Invite sent to ${result.phoneNumber}. Enter the 6-digit code or have them reply with it.")
            }
            is SmsVerification.SendInviteResult.RateLimited -> {
                toast(result.decision.reason ?: "Please wait before sending another invite")
            }
            is SmsVerification.SendInviteResult.Error -> {
                toast(result.message)
            }
        }
        refreshStep4Ui()
    }

    private fun verifyStep4Code() {
        val entered = step4CodeInput?.text?.toString().orEmpty().trim()
        if (entered.isEmpty()) {
            toast("Enter the 6-digit verification code")
            return
        }
        when (val result = SmsVerification.verifyCodeManually(this, entered)) {
            is SmsVerification.VerifyResult.Verified -> {
                step4CodeInput?.setText("")
                toast("Phone number ${result.phoneNumber} verified!")
            }
            is SmsVerification.VerifyResult.WrongCode -> {
                toast("Incorrect code (${result.attemptsLeft} attempt(s) left)")
            }
            is SmsVerification.VerifyResult.Expired -> {
                step4CodeInput?.setText("")
                toast("Verification code expired. Send a new invite to try again.")
            }
            is SmsVerification.VerifyResult.TooManyWrongAttempts -> {
                step4CodeInput?.setText("")
                toast("Too many incorrect guesses. Send a new invite to try again.")
            }
            is SmsVerification.VerifyResult.NoPending -> {
                toast("Send a verification invite first")
            }
        }
        refreshStep4Ui()
    }

    private fun handleStep4Next() {
        if (!isFirstSetup) {
            goToStep(STEP_WATCHER)
            return
        }
        val candidate = buildStep4CandidateNumber()
        if (candidate.isEmpty()) {
            goToStep(STEP_WATCHER)
            return
        }
        if (!Prefs.isValidPhoneNumber(candidate)) {
            toast("Enter a valid phone number, or leave it blank to set up later")
            return
        }
        if (SmsVerification.isAlreadyVerifiedNumber(this, candidate)) {
            goToStep(STEP_WATCHER)
            return
        }

        val pending = SmsVerification.getPending(this)
        val hasPendingForCandidate = pending != null && pending.phoneNumber == candidate
        val primaryLabel = if (hasPendingForCandidate) "Stay & Verify" else "Send Invite"
        showManagedDialog(
            AeroGlassUi.createGlassDialog(
                context = this,
                title = "Phone Number Not Verified",
                message = "To prevent sending alerts to the wrong number, $candidate must be verified with a 6-digit invite code before it is saved.\n\n" +
                    "You can verify it now (by entering the code or having them reply to the invite text), or skip adding a number for now and set it up later under PIN Settings → Text Message Alerts.",
                positiveText = primaryLabel,
                onPositive = { dlg ->
                    dlg.dismiss()
                    if (!hasPendingForCandidate) {
                        triggerStep4InviteSend(candidate)
                    }
                },
                negativeText = "Skip Number",
                onNegative = { dlg ->
                    dlg.dismiss()
                    phoneDraft = ""
                    step4PhoneInput?.setText("")
                    SmsVerification.cancelPending(this)
                    goToStep(STEP_WATCHER)
                },
            ),
        )
    }

    // ---- Screen 5: Check for Watcher App ----

    private fun startWatcherCheck() {
        cancelWatcherProbeTimeout()
        val installed = PeerLink.isWatcherInstalled(this)
        if (!installed) {
            watcherProbePending = false
            watcherInitialProbeDone = true
            watcherAlreadySetUpOnArrival = false
            watcherSetupConfirmed = false
            renderStep5Watcher()
            return
        }

        watcherProbePending = !watcherInitialProbeDone
        renderStep5Watcher()
        PeerLink.probeWatcherSetup(this)

        val timeout = Runnable {
            if (currentStep == STEP_WATCHER && watcherProbePending) {
                watcherProbePending = false
                watcherInitialProbeDone = true
                renderStep5Watcher()
            }
        }
        watcherProbeTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, WATCHER_PROBE_TIMEOUT_MS)
    }

    private fun handleWatcherProbeResult(setupComplete: Boolean) {
        cancelWatcherProbeTimeout()
        val wasInitialCheck = !watcherInitialProbeDone
        watcherProbePending = false
        watcherInitialProbeDone = true
        watcherSetupConfirmed = setupComplete
        if (wasInitialCheck && setupComplete) {
            watcherAlreadySetUpOnArrival = true
        }
        renderStep5Watcher()
    }

    private fun cancelWatcherProbeTimeout() {
        watcherProbeTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        watcherProbeTimeoutRunnable = null
    }

    private fun renderStep5Watcher() {
        val dp = { value: Float -> AeroGlassUi.dp(this, value) }
        val column = baseColumn()
        if (!isFirstSetup) {
            column.addView(menuBackButton())
        }

        val installed = PeerLink.isWatcherInstalled(this)
        val disabled = PeerLink.isWatcherDisabled(this)

        if (watcherAlreadySetUpOnArrival && installed && watcherSetupConfirmed) {
            column.addView(headingView("Watcher Is Already Set Up"))
            column.addView(
                TakeABreakWindowView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(186f), dp(144f)).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        topMargin = dp(4f)
                        bottomMargin = dp(12f)
                    }
                },
            )
            column.addView(
                infoCard(
                    "Take a Break Watcher is installed and ready to send SMS alerts if Take a Break is ever disabled or deleted.",
                ),
            )
            column.addView(
                primaryButton(if (isFirstSetup) "Next" else "Done", AeroGlassUi.GlassTone.LIQUID_SKY) {
                    proceedPastStep5()
                },
            )
            setScrollContent(column)
            return
        }

        column.addView(headingView("Set Up Take a Break Watcher"))

        if (!installed) {
            val message = if (disabled) {
                "Take a Break Watcher is currently disabled. Please enable it in Android Settings so it can alert via SMS if Take a Break is ever disabled or deleted."
            } else {
                "Take a Break Watcher must be installed to alert via SMS if Take a Break is ever disabled or deleted."
            }
            column.addView(AeroGlassUi.createGlassNotice(this, message, isWarning = true))
        } else if (watcherProbePending) {
            column.addView(infoCard("Checking Take a Break Watcher status..."))
        } else if (watcherSetupConfirmed) {
            column.addView(
                infoCard("Take a Break Watcher setup is complete and SMS permissions are granted."),
            )
        } else {
            column.addView(
                infoCard(
                    "Take a Break Watcher is installed, but its SMS permissions setup is not complete yet.",
                ),
            )
            column.addView(
                primaryButton("Continue Setup on Watcher App") {
                    launchWatcherApp()
                },
            )
        }

        val continueBtn = primaryButton(
            if (isFirstSetup) "Continue" else "Done",
            AeroGlassUi.GlassTone.LIQUID_SKY,
        ) {
            proceedPastStep5()
        }.apply {
            isEnabled = installed && watcherSetupConfirmed
        }
        column.addView(continueBtn)

        setScrollContent(column)
    }

    private fun launchWatcherApp() {
        val launch = packageManager.getLaunchIntentForPackage(PeerLink.PARTNER)
        if (launch != null) {
            try {
                startActivity(launch)
            } catch (_: Exception) {
                toast("Could not open Take a Break Watcher")
            }
        } else {
            toast("Take a Break Watcher is not installed")
        }
    }

    private fun proceedPastStep5() {
        if (!isFirstSetup) {
            finish()
            return
        }
        if (Prefs.isPinSet(this)) {
            goToStep(STEP_APP_BLOCKING)
        } else {
            goToStep(STEP_PIN)
        }
    }

    // ---- Screen 6: Set a PIN ----

    private fun renderStep6Pin() {
        val dp = { value: Float -> AeroGlassUi.dp(this, value) }
        val column = baseColumn()
        column.addView(headingView("Thank You for Your Patience."))

        val formCard = AeroGlassUi.createGlassCard(this, cornerDp = 24f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(12f)
            }
        }
        formCard.addView(AeroGlassUi.createSectionTitle(this, "Set a PIN: 4 digits or longer."))
        formCard.addView(
            AeroGlassUi.createBodyText(
                this,
                "We highly recommend that the user of this phone avoid knowing the PIN. Someone else close to the user should set the PIN to avoid the temptation to simply bypass the limits. Whoever sets the PIN should write it down in a secure place. If there is an emergency or a critical error, Take a Break can still be deleted.",
                secondary = true,
            ),
        )

        val pinInput = AeroGlassUi.createGlassInput(
            this,
            "Enter PIN (4+ digits)",
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
        ).apply {
            setText(pinDraft)
            setSelection(text?.length ?: 0)
        }
        val confirmInput = AeroGlassUi.createGlassInput(
            this,
            "Confirm PIN",
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
        ).apply {
            setText(pinConfirmDraft)
            setSelection(text?.length ?: 0)
        }
        step6PinInput = pinInput
        step6ConfirmInput = confirmInput

        val saveBtn = primaryButton("Save PIN", AeroGlassUi.GlassTone.LIQUID_SKY) {
            val pin = pinInput.text?.toString().orEmpty()
            val confirm = confirmInput.text?.toString().orEmpty()
            if (pin.length < 4) {
                toast("PIN must be at least 4 digits")
                return@primaryButton
            }
            if (pin != confirm) {
                toast("PINs do not match")
                return@primaryButton
            }
            Prefs.setPin(this, pin)
            pinDraft = ""
            pinConfirmDraft = ""
            toast("PIN saved")
            goToStep(STEP_APP_BLOCKING)
        }

        formCard.addView(pinInput)
        formCard.addView(confirmInput)
        formCard.addView(saveBtn)
        column.addView(formCard)
        setScrollContent(column)
    }

    // ---- Screen 7: Set Up App Blocking ----

    private fun renderStep7AppBlocking() {
        ProtectedPackages.invalidate()
        if (!lockedPackagesLoaded) {
            selectedLockedPackages.clear()
            selectedLockedPackages.addAll(
                Prefs.getLockedPackages(this).filterNot { ProtectedPackages.isProtected(this, it) },
            )
            lockedPackagesLoaded = true
        }

        val dp = { value: Float -> AeroGlassUi.dp(this, value) }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        root.addView(headingView("Set Up App Blocking"))
        root.addView(
            AeroGlassUi.createGlassNotice(
                this,
                "Apps can be added or removed later (PIN must be entered).\n" +
                    "Block apps without a PIN entry. These apps will now only be usable while supervised.\n" +
                    "Suggestions: VPNs, Unrestricted Browsers, Shopping apps, Social Media.\n" +
                    "Apps like Phone and Settings cannot be blocked.",
                isWarning = false,
            ).apply {
                gravity = Gravity.START
            },
        )

        val listContainer = AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
            setPadding(dp(14f), dp(8f), dp(14f), dp(10f))
        }

        val apps = AppList.controllableApps(this)
        apps.forEachIndexed { index, (pkg, label) ->
            if (index > 0) {
                listContainer.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 2f))
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4f), dp(8f), dp(4f), dp(8f))
            }

            val cb = AeroGlassUi.createBareGlassCheckBox(this, selectedLockedPackages.contains(pkg)) { isChecked ->
                if (isChecked) {
                    selectedLockedPackages.add(pkg)
                } else {
                    selectedLockedPackages.remove(pkg)
                }
                refreshStep7ActionButton()
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10f), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            textCol.addView(
                TextView(this).apply {
                    text = label
                    textSize = 15.5f
                    typeface = AeroGlassUi.minimalistFont(light = false)
                    setTextColor(AeroGlassUi.TEXT_BLACK)
                },
            )
            textCol.addView(
                TextView(this).apply {
                    text = pkg
                    textSize = 12.5f
                    typeface = AeroGlassUi.minimalistFont(light = false)
                    setTextColor(AeroGlassUi.TEXT_SECONDARY)
                },
            )

            row.setOnClickListener { cb.isChecked = !cb.isChecked }
            row.addView(cb)
            row.addView(textCol)
            listContainer.addView(row)
        }

        val scroll = ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(listContainer)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ).apply {
                topMargin = dp(8f)
                bottomMargin = dp(8f)
            }
        }

        val actionBtn = primaryButton("Skip", AeroGlassUi.GlassTone.LIQUID_SKY) {
            val kept = selectedLockedPackages
                .asSequence()
                .filterNot { ProtectedPackages.isProtected(this, it) }
                .toSet()
            Prefs.setLockedPackages(this, kept)
            goToStep(STEP_TIME_LIMITS)
        }
        step7ActionBtn = actionBtn

        root.addView(scroll)
        root.addView(actionBtn)
        setContentView(AeroGlassUi.wrapFixedScreen(this, root))
        refreshStep7ActionButton()
    }

    private fun refreshStep7ActionButton() {
        step7ActionBtn?.text = if (selectedLockedPackages.isEmpty()) "Skip" else "Save"
    }

    // ---- Screen 8: Set Up Time Limits ----

    private fun renderStep8TimeLimits() {
        val dp = { value: Float -> AeroGlassUi.dp(this, value) }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val backBtn = AeroGlassUi.createTopBarBackButton(this, "Back") {
            goToStep(STEP_APP_BLOCKING)
        }

        root.addView(backBtn)
        root.addView(headingView("Set Up Time Limits"))
        root.addView(
            AeroGlassUi.createGlassNotice(
                this,
                "Limits can be added or removed later (PIN must be entered).\n" +
                    "Set daily time limits for apps. Once an app reaches its daily limit, it will be blocked until midnight unless unlocked with your PIN.\n" +
                    "Suggestions: Social Media, Video Streaming, Games, News.\n" +
                    "Apps like Phone and Settings cannot be blocked.",
                isWarning = false,
            ).apply {
                gravity = Gravity.START
            },
        )

        val listContainer = AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
            setPadding(dp(16f), dp(8f), dp(16f), dp(10f))
        }
        step8Container = listContainer

        val scroll = ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(listContainer)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ).apply {
                topMargin = dp(8f)
                bottomMargin = dp(8f)
            }
        }

        val actionBtn = primaryButton("Skip", AeroGlassUi.GlassTone.LIQUID_SKY) {
            attemptFinishSetup()
        }
        step8ActionBtn = actionBtn

        root.addView(scroll)
        root.addView(actionBtn)
        setContentView(AeroGlassUi.wrapFixedScreen(this, root))
        refreshStep8List()
    }

    private fun refreshStep8List() {
        val dp = { value: Float -> AeroGlassUi.dp(this, value) }
        val container = step8Container ?: return
        container.removeAllViews()
        val allLimits = Prefs.getAllLimits(this)
        val apps = AppList.controllableApps(this)

        apps.forEachIndexed { index, (pkg, label) ->
            if (index > 0) {
                container.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 2f))
            }

            val currentMin = allLimits[pkg] ?: 0
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4f), dp(10f), dp(4f), dp(10f))
                setOnClickListener { showSetLimitDialog(pkg, label) }
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            textCol.addView(
                TextView(this).apply {
                    text = label
                    textSize = 15.5f
                    typeface = AeroGlassUi.minimalistFont(light = false)
                    setTextColor(AeroGlassUi.TEXT_BLACK)
                },
            )
            textCol.addView(
                TextView(this).apply {
                    text = if (currentMin > 0) "Limit: ${currentMin / 60}h ${currentMin % 60}m" else "No limit"
                    textSize = 13f
                    typeface = AeroGlassUi.minimalistFont(light = false)
                    setTextColor(if (currentMin > 0) AeroGlassUi.ACCENT_SKY else AeroGlassUi.TEXT_SECONDARY)
                },
            )

            val chevron = TextView(this).apply {
                text = "\u203A"
                textSize = 20f
                typeface = AeroGlassUi.minimalistFont(light = true)
                setTextColor(AeroGlassUi.TEXT_MUTED)
                setPadding(dp(12f), 0, dp(4f), 0)
            }

            row.addView(textCol)
            row.addView(chevron)
            container.addView(row)
        }

        step8ActionBtn?.text = if (allLimits.isEmpty()) "Skip" else "Save"
    }

    private fun showSetLimitDialog(pkg: String, label: String) {
        val dp = { value: Float -> AeroGlassUi.dp(this, value) }
        val current = Prefs.getLimitMinutes(this, pkg)
        val inputLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2f), dp(6f), dp(2f), dp(6f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val hoursEt = AeroGlassUi.createGlassInput(
            this,
            "Hours",
            InputType.TYPE_CLASS_NUMBER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6f)
            }
            if (current > 0) setText((current / 60).toString())
        }
        val minEt = AeroGlassUi.createGlassInput(
            this,
            "Minutes",
            InputType.TYPE_CLASS_NUMBER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6f)
            }
            if (current > 0) setText((current % 60).toString())
        }
        inputLayout.addView(hoursEt)
        inputLayout.addView(minEt)

        showManagedDialog(
            AeroGlassUi.createGlassDialog(
                context = this,
                title = "Set limit for $label",
                customView = inputLayout,
                positiveText = "Set",
                onPositive = { dlg ->
                    val h = hoursEt.text.toString().toIntOrNull() ?: 0
                    val m = minEt.text.toString().toIntOrNull() ?: 0
                    val total = ((h * 60) + m).coerceIn(0, (23 * 60) + 59)
                    Prefs.setLimitMinutes(this, pkg, total)
                    toast(if (total > 0) "Limit set" else "Limit cleared")
                    dlg.dismiss()
                    refreshStep8List()
                },
                negativeText = "Cancel",
                onNegative = { it.dismiss() },
                neutralText = "Clear",
                onNeutral = { dlg ->
                    Prefs.setLimitMinutes(this, pkg, 0)
                    toast("Limit cleared")
                    dlg.dismiss()
                    refreshStep8List()
                },
                maxWidthDp = 380f,
            ),
        )
    }

    private fun attemptFinishSetup() {
        val noLocks = Prefs.getLockedPackages(this).isEmpty()
        val noLimits = Prefs.getAllLimits(this).isEmpty()
        if (noLocks && noLimits) {
            showManagedDialog(
                AeroGlassUi.createGlassDialog(
                    context = this,
                    title = "No Apps Blocked or Limited",
                    message = "You have not selected any apps to PIN-block or set time limits on. You can add them later from PIN Settings on the home screen. Do you want to continue to the setup summary?",
                    positiveText = "Continue",
                    onPositive = { dlg ->
                        dlg.dismiss()
                        goToStep(STEP_COMPLETE)
                    },
                    negativeText = "Go Back",
                    onNegative = { it.dismiss() },
                ),
            )
            return
        }
        goToStep(STEP_COMPLETE)
    }

    // ---- Screen 9: All Done / Setup Review ----

    private fun renderStep9Complete() {
        val dp = { value: Float -> AeroGlassUi.dp(this, value) }
        val column = baseColumn()

        val backBtn = AeroGlassUi.createTopBarBackButton(this, "Back") {
            goToStep(STEP_TIME_LIMITS)
        }
        column.addView(backBtn)

        column.addView(AeroGlassUi.createTitle(this, "You're All Set!", sizeSp = 31f, centered = true))
        column.addView(
            TakeABreakWindowView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(204f), dp(156f)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = dp(4f)
                    bottomMargin = dp(12f)
                }
            },
        )

        val appLabels = AppList.controllableApps(this).toMap()
        val accEnabled = isAccessibilityEnabled(this)
        val watcherInstalled = PeerLink.isWatcherInstalled(this)
        val phoneNumber = Prefs.getSmsPhoneNumber(this)
        val hasVerifiedPhone = Prefs.isValidPhoneNumber(phoneNumber)
        val lockedPkgs = Prefs.getLockedPackages(this)
        val limits = Prefs.getAllLimits(this)

        val lockedSummary = if (lockedPkgs.isEmpty()) {
            "None yet"
        } else {
            val names = lockedPkgs.map { appLabels[it] ?: it }.sorted()
            val preview = names.take(4).joinToString(", ")
            val extra = if (names.size > 4) " + ${names.size - 4} more" else ""
            "${names.size} app${if (names.size == 1) "" else "s"} ($preview$extra)"
        }

        val limitsSummary = if (limits.isEmpty()) {
            "None yet"
        } else {
            val entries = limits.entries
                .map { (pkg, mins) ->
                    val name = appLabels[pkg] ?: pkg
                    val h = mins / 60
                    val m = mins % 60
                    val dur = when {
                        (h > 0) && (m > 0) -> "${h}h ${m}m"
                        h > 0 -> "${h}h"
                        else -> "${m}m"
                    }
                    "$name ($dur)"
                }
                .sorted()
            val preview = entries.take(4).joinToString(", ")
            val extra = if (entries.size > 4) " + ${entries.size - 4} more" else ""
            "${entries.size} app${if (entries.size == 1) "" else "s"} ($preview$extra)"
        }

        val reviewCard = AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(12f)
            }
        }
        reviewCard.addView(AeroGlassUi.createSectionTitle(this, "Setup Review"))
        reviewCard.addView(
            buildReviewRow(
                label = "Accessibility Service",
                value = if (accEnabled) "Enabled" else "Off",
                highlight = accEnabled,
            ),
        )
        reviewCard.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 4f))
        reviewCard.addView(
            buildReviewRow(
                label = "Take a Break Watcher",
                value = if (watcherInstalled) "Set up & monitoring" else "Not installed",
                highlight = watcherInstalled,
            ),
        )
        reviewCard.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 4f))
        reviewCard.addView(
            buildReviewRow(
                label = "PIN Protection",
                value = if (Prefs.isPinSet(this)) "Set" else "Not set",
                highlight = Prefs.isPinSet(this),
            ),
        )
        reviewCard.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 4f))
        reviewCard.addView(
            buildReviewRow(
                label = "Alert Phone Number",
                value = if (hasVerifiedPhone) "Verified ($phoneNumber)" else "Not set (optional)",
                highlight = hasVerifiedPhone,
            ),
        )
        reviewCard.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 4f))
        reviewCard.addView(
            buildReviewRow(
                label = "PIN-Locked Apps",
                value = lockedSummary,
                highlight = lockedPkgs.isNotEmpty(),
            ),
        )
        reviewCard.addView(AeroGlassUi.createDivider(this, verticalMarginDp = 4f))
        reviewCard.addView(
            buildReviewRow(
                label = "Daily Time Limits",
                value = limitsSummary,
                highlight = limits.isNotEmpty(),
            ),
        )
        column.addView(reviewCard)

        val nextCard = AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(14f)
            }
        }
        nextCard.addView(AeroGlassUi.createSectionTitle(this, "What Happens Next"))
        nextCard.addView(
            AeroGlassUi.createBodyText(
                this,
                "Take a Break is now active in the background and will automatically protect your locked apps and daily limits.\n\n" +
                    "• View your screen time anytime under Time Spent on Apps (no PIN needed).\n" +
                    "• Open PIN Settings on the home screen whenever you want to update blocked apps, time limits, SMS alerts, or your PIN.",
                secondary = true,
            ).apply {
                setPadding(0, 0, 0, 0)
            },
        )
        column.addView(nextCard)

        column.addView(
            primaryButton("Go to Home Screen", AeroGlassUi.GlassTone.LIQUID_SKY) {
                finishFirstSetup()
            },
        )

        setScrollContent(column)
    }

    private fun buildReviewRow(label: String, value: String, highlight: Boolean): LinearLayout {
        val dp = { v: Float -> AeroGlassUi.dp(this, v) }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(3f), 0, dp(3f))
            addView(
                TextView(this@PermissionsSetupActivity).apply {
                    text = label
                    textSize = 13f
                    typeface = AeroGlassUi.minimalistFont(light = false)
                    setTextColor(AeroGlassUi.TEXT_SECONDARY)
                },
            )
            addView(
                TextView(this@PermissionsSetupActivity).apply {
                    text = value
                    textSize = 15f
                    typeface = AeroGlassUi.minimalistFont(light = false)
                    setTextColor(if (highlight) AeroGlassUi.ACCENT_SKY else AeroGlassUi.TEXT_BLACK)
                    setPadding(0, dp(1f), 0, 0)
                },
            )
        }
    }

    private fun finishFirstSetup() {
        Prefs.setSetupComplete(this, complete = true)
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        finish()
    }

    // ---- Shared Helpers ----

    private fun hasSmsPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        toast("Tap Take a Break, dismiss \"Restricted Settings\" if shown, and return to app")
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

    private fun showRestrictedSettingsDialog(forSms: Boolean) {
        val nextStepText = if (forSms) {
            "4. Return to Take a Break and tap Grant SMS Permission again (or enable SMS under Permissions → SMS)."
        } else {
            "4. Return to Take a Break and tap Enable Accessibility Service again (the shortcut option is not needed)."
        }
        showManagedDialog(
            AeroGlassUi.createGlassDialog(
                context = this,
                title = "Allow Restricted Settings",
                message = "On Android 13+ and GrapheneOS, Android hides \"Allow restricted settings\" if App Info is opened directly. You must open it from Settings → Apps → All apps:\n\n" +
                    "1. Tap Open Apps Settings below (or go to Settings → Apps → See all apps) and select Take a Break.\n\n" +
                    "2. Tap the ⋮ menu in the top-right corner (or scroll down on Android 15+ / GrapheneOS).\n\n" +
                    "3. Tap Allow restricted settings.\n\n" +
                    nextStepText,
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

    private fun showManagedDialog(dialog: Dialog) {
        dismissActiveDialog()
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        dialog.show()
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

    private fun baseColumn(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
    }

    private fun setScrollContent(column: LinearLayout) {
        setContentView(AeroGlassUi.wrapScrollableScreen(this, column))
    }

    private fun headingView(text: String): TextView = AeroGlassUi.createTitle(this, text)

    private fun infoCard(text: String): LinearLayout {
        val dp = { value: Float -> AeroGlassUi.dp(this, value) }
        return AeroGlassUi.createGlassCard(this, cornerDp = 22f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(12f)
            }
            addView(
                AeroGlassUi.createBodyText(this@PermissionsSetupActivity, text).apply {
                    setPadding(0, 0, 0, 0)
                },
            )
        }
    }

    private fun primaryButton(
        label: String,
        tone: AeroGlassUi.GlassTone = AeroGlassUi.GlassTone.LIQUID_CLEAR,
        onClick: () -> Unit,
    ): Button = AeroGlassUi.createGlassButton(this, label, tone, onClick)

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private class PhoneDashTextWatcher(
        private val editText: EditText,
        private val useDashFormatting: () -> Boolean,
    ) : TextWatcher {
        private var formatting = false

        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

        override fun afterTextChanged(s: Editable?) {
            if (formatting || s == null || !useDashFormatting()) return
            formatting = true
            try {
                val raw = s.toString()
                val cursor = editText.selectionStart.coerceIn(0, raw.length)
                val digitsBeforeCursor = raw.substring(0, cursor).count { it.isDigit() }
                val digits = raw.filter { it.isDigit() }
                val formatted = formatPhoneWithDashes(digits)
                if (formatted != raw) {
                    s.replace(0, s.length, formatted)
                    var newCursor = 0
                    var seenDigits = 0
                    while ((newCursor < formatted.length) && (seenDigits < digitsBeforeCursor)) {
                        if (formatted[newCursor].isDigit()) {
                            seenDigits++
                        }
                        newCursor++
                    }
                    editText.setSelection(newCursor.coerceIn(0, formatted.length))
                }
            } finally {
                formatting = false
            }
        }
    }

    private data class CountryCode(val label: String, val prefix: String)

    companion object {
        const val EXTRA_FIRST_SETUP = "first_setup"

        private const val SMS_REQUEST = 3001
        private const val WATCHER_PROBE_TIMEOUT_MS = 800L

        private const val STEP_WELCOME = 1
        private const val STEP_ACCESSIBILITY = 2
        private const val STEP_RESTRICTED_SETTINGS = 3
        private const val STEP_SMS = 4
        private const val STEP_WATCHER = 5
        private const val STEP_PIN = 6
        private const val STEP_APP_BLOCKING = 7
        private const val STEP_TIME_LIMITS = 8
        private const val STEP_COMPLETE = 9

        private const val STATE_STEP = "setup_step"
        private const val STATE_AWAITING_ACC = "awaiting_acc"
        private const val STATE_SMS_DENIED = "sms_denied"
        private const val STATE_COUNTRY_INDEX = "country_index"
        private const val STATE_PHONE_DRAFT = "phone_draft"
        private const val STATE_WATCHER_PROBE_DONE = "watcher_probe_done"
        private const val STATE_WATCHER_ALREADY_SETUP = "watcher_already_setup"
        private const val STATE_WATCHER_CONFIRMED = "watcher_confirmed"
        private const val STATE_PIN_DRAFT = "pin_draft"
        private const val STATE_PIN_CONFIRM_DRAFT = "pin_confirm_draft"
        private const val STATE_LOCKED_PKGS = "locked_pkgs"

        private val COUNTRY_CODES = listOf(
            CountryCode("+1 (US/CA)", "+1"),
            CountryCode("+44 (UK)", "+44"),
            CountryCode("+61 (AU)", "+61"),
            CountryCode("+64 (NZ)", "+64"),
            CountryCode("+33 (FR)", "+33"),
            CountryCode("+49 (DE)", "+49"),
            CountryCode("+34 (ES)", "+34"),
            CountryCode("+39 (IT)", "+39"),
            CountryCode("+52 (MX)", "+52"),
            CountryCode("+55 (BR)", "+55"),
            CountryCode("+91 (IN)", "+91"),
            CountryCode("+81 (JP)", "+81"),
            CountryCode("+82 (KR)", "+82"),
            CountryCode("+86 (CN)", "+86"),
            CountryCode("Other", ""),
        )

        private fun formatPhoneWithDashes(digits: String): String {
            if (digits.length <= 3) return digits
            if (digits.length <= 6) return "${digits.substring(0, 3)}-${digits.substring(3)}"
            if (digits.length <= 10) {
                return "${digits.substring(0, 3)}-${digits.substring(3, 6)}-${digits.substring(6)}"
            }
            return "${digits.substring(0, 3)}-${digits.substring(3, 6)}-${digits.substring(6, 10)}-${digits.substring(10)}"
        }
    }
}
