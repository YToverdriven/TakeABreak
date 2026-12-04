package com.takeabreak.controller

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import org.json.JSONArray
import java.security.SecureRandom

/**
 * Manages phone-number consent & ownership verification for SMS alerts.
 *
 * Before Take a Break saves a new alert phone number (or syncs it to Watcher), it sends a warm,
 * welcoming invite SMS containing a randomly generated 6-digit code. The recipient can either:
 *  - share the code with the user to enter manually, or
 *  - reply directly to the text message with the code so [SmsVerificationReceiver] verifies the
 *    number automatically.
 *
 * Anti-spam guarantees:
 *  - Unverified phone numbers are never saved to [Prefs] or synced to Watcher.
 *  - Consecutive invite sends require a 60-second spacing.
 *  - At most 3 invite sends are permitted before a 6-hour cooldown blocks further invite attempts
 *    (persisted across restarts and unaffected by cancelling a pending challenge).
 *  - Each generated code expires after 15 minutes and is invalidated after 5 wrong manual guesses.
 */
object SmsVerification {
    const val ACTION_VERIFICATION_UPDATED = "com.takeabreak.controller.SMS_VERIFICATION_UPDATED"
    const val EXTRA_VERIFIED_NUMBER = "verified_number"
    const val EXTRA_AUTO_VERIFIED = "auto_verified"

    const val CODE_LENGTH = 6
    const val CODE_EXPIRY_MS = 15 * 60_000L
    const val RESEND_SPACING_MS = 60_000L
    const val MAX_SENDS_BEFORE_COOLDOWN = 3
    const val LONG_COOLDOWN_MS = 6 * 60 * 60_000L
    const val MAX_VERIFY_ATTEMPTS = 5

    private const val TAG = "TakeABreak"
    private const val PREFS = "sms_verification"
    private const val KEY_PENDING_PHONE = "pending_phone"
    private const val KEY_PENDING_CODE = "pending_code"
    private const val KEY_PENDING_CREATED_AT = "pending_created_at"
    private const val KEY_PENDING_EXPIRES_AT = "pending_expires_at"
    private const val KEY_PENDING_WRONG_ATTEMPTS = "pending_wrong_attempts"
    private const val KEY_SEND_TIMESTAMPS = "send_timestamps"
    private const val KEY_COOLDOWN_UNTIL = "cooldown_until"

    private val secureRandom = SecureRandom()

    data class PendingChallenge(
        val phoneNumber: String,
        val code: String,
        val createdAt: Long,
        val expiresAt: Long,
        val wrongAttempts: Int,
    )

    data class RateLimitDecision(
        val allowed: Boolean,
        val waitMs: Long,
        val isLongCooldown: Boolean,
        val attemptsRemaining: Int,
        val reason: String?,
    )

    sealed class SendInviteResult {
        data class Sent(val phoneNumber: String, val attemptsRemaining: Int) : SendInviteResult()
        data class RateLimited(val decision: RateLimitDecision) : SendInviteResult()
        data class Error(val message: String) : SendInviteResult()
    }

    sealed class VerifyResult {
        data class Verified(val phoneNumber: String) : VerifyResult()
        data class WrongCode(val attemptsLeft: Int) : VerifyResult()
        object Expired : VerifyResult()
        object TooManyWrongAttempts : VerifyResult()
        object NoPending : VerifyResult()
    }

    // ---- Pure testable helpers ----

    fun generateCode(random: SecureRandom = secureRandom): String {
        val number = 100_000 + random.nextInt(900_000)
        return number.toString()
    }

    fun buildInviteMessage(code: String): String =
        "Hi! Someone close to you would like to add you as their Take a Break accountability " +
            "partner to receive screen-time updates and alerts. To confirm, share code $code " +
            "with them or reply to this text with $code. If this wasn't expected, you can safely " +
            "ignore this message."

    fun normalizeCodeInput(raw: String): String = raw.filter { it.isDigit() }

    /**
     * Evaluates whether another verification invite SMS may be sent at [now].
     */
    fun evaluateSendRateLimit(
        sendTimestamps: List<Long>,
        cooldownUntil: Long,
        now: Long,
    ): RateLimitDecision {
        if (cooldownUntil > now) {
            val wait = cooldownUntil - now
            return RateLimitDecision(
                allowed = false,
                waitMs = wait,
                isLongCooldown = true,
                attemptsRemaining = 0,
                reason = "Too many verification invites sent. Please wait ${formatDuration(wait)} before trying again.",
            )
        }

        val recent = sendTimestamps.filter { (it <= now) && ((now - it) < LONG_COOLDOWN_MS) }
        if (recent.size >= MAX_SENDS_BEFORE_COOLDOWN) {
            val oldest = recent.min()
            val wait = ((oldest + LONG_COOLDOWN_MS) - now).coerceAtLeast(1_000L)
            return RateLimitDecision(
                allowed = false,
                waitMs = wait,
                isLongCooldown = true,
                attemptsRemaining = 0,
                reason = "Too many verification invites sent. Please wait ${formatDuration(wait)} before trying again.",
            )
        }

        val lastSend = recent.maxOrNull()
        val remaining = (MAX_SENDS_BEFORE_COOLDOWN - recent.size).coerceAtLeast(0)
        if ((lastSend != null) && ((now - lastSend) < RESEND_SPACING_MS)) {
            val wait = RESEND_SPACING_MS - (now - lastSend)
            return RateLimitDecision(
                allowed = false,
                waitMs = wait,
                isLongCooldown = false,
                attemptsRemaining = remaining,
                reason = "Please wait ${formatDuration(wait)} before sending another invite.",
            )
        }

        return RateLimitDecision(
            allowed = true,
            waitMs = 0L,
            isLongCooldown = false,
            attemptsRemaining = remaining,
            reason = null,
        )
    }

    /**
     * Records a successful invite send at [now] and returns the pruned timestamp list and updated
     * [cooldownUntil] timestamp (set to `now + LONG_COOLDOWN_MS` once the limit is reached).
     */
    fun recordSendTimestamp(
        existingTimestamps: List<Long>,
        now: Long,
    ): Pair<List<Long>, Long> {
        val recent = existingTimestamps
            .filter { (it <= now) && ((now - it) < LONG_COOLDOWN_MS) }
            .toMutableList()
        recent.add(now)
        val cooldownUntil = if (recent.size >= MAX_SENDS_BEFORE_COOLDOWN) {
            now + LONG_COOLDOWN_MS
        } else {
            0L
        }
        return recent to cooldownUntil
    }

    /**
     * Compares two phone numbers tolerating formatting differences and country-code / trunk-0
     * prefixes (for example `+15551234567` vs `5551234567`, or `+447700900123` vs `07700900123`).
     */
    fun phoneNumbersMatch(a: String, b: String): Boolean {
        val da = a.filter { it.isDigit() }
        val db = b.filter { it.isDigit() }
        if (da.isEmpty() || db.isEmpty()) return false
        if (da == db) return true

        val longer = if (da.length >= db.length) da else db
        val shorter = if (da.length >= db.length) db else da
        if (shorter.length < 7) return false

        val diff = longer.length - shorter.length
        if ((diff in 1..4) && longer.endsWith(shorter)) {
            return true
        }
        if (shorter.startsWith("0") && (shorter.length >= 8)) {
            val national = shorter.drop(1)
            val nationalDiff = longer.length - national.length
            if ((nationalDiff in 1..4) && longer.endsWith(national)) {
                return true
            }
        }
        return false
    }

    /**
     * Returns true if [messageBody] contains [expectedCode] as a standalone 6-digit code
     * (optionally separated in the middle by a single space or hyphen, e.g. `482 913` or `482-913`).
     */
    fun containsVerificationCode(messageBody: String, expectedCode: String): Boolean {
        if ((expectedCode.length != CODE_LENGTH) || !expectedCode.all { it.isDigit() }) return false
        val firstHalf = expectedCode.substring(0, 3)
        val secondHalf = expectedCode.substring(3, 6)
        val regex = Regex("(?<!\\d)$firstHalf[\\s-]?$secondHalf(?!\\d)")
        return regex.containsMatchIn(messageBody)
    }

    fun formatDuration(ms: Long): String {
        val totalSeconds = ((ms + 999L) / 1000L).coerceAtLeast(1L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return when {
            (hours > 0L) && (minutes > 0L) -> "${hours}h ${minutes}m"
            hours > 0L -> "${hours}h"
            minutes > 0L -> "${minutes}m"
            else -> "${seconds}s"
        }
    }

    // ---- Stateful Android API ----

    fun hasSendSmsPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED

    fun hasReceiveSmsPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECEIVE_SMS) ==
            PackageManager.PERMISSION_GRANTED

    fun isAlreadyVerifiedNumber(context: Context, rawNumber: String): Boolean {
        val saved = Prefs.getSmsPhoneNumber(context)
        if (!Prefs.isValidPhoneNumber(saved)) return false
        val normalized = Prefs.normalizePhoneNumber(rawNumber)
        return normalized.isNotEmpty() && (saved == normalized)
    }

    @Synchronized
    fun getPending(context: Context, now: Long = System.currentTimeMillis()): PendingChallenge? {
        val p = prefs(context.applicationContext)
        val phone = p.getString(KEY_PENDING_PHONE, "") ?: ""
        val code = p.getString(KEY_PENDING_CODE, "") ?: ""
        if (phone.isEmpty() || code.isEmpty()) return null
        val createdAt = p.getLong(KEY_PENDING_CREATED_AT, 0L)
        val expiresAt = p.getLong(KEY_PENDING_EXPIRES_AT, 0L)
        val wrongAttempts = p.getInt(KEY_PENDING_WRONG_ATTEMPTS, 0)
        if ((expiresAt <= 0L) || (now >= expiresAt)) {
            clearPendingOnly(context.applicationContext)
            return null
        }
        return PendingChallenge(phone, code, createdAt, expiresAt, wrongAttempts)
    }

    @Synchronized
    fun hasActivePending(context: Context): Boolean = getPending(context) != null

    @Synchronized
    fun getSendRateLimit(context: Context, now: Long = System.currentTimeMillis()): RateLimitDecision {
        val app = context.applicationContext
        val timestamps = loadSendTimestamps(app)
        val cooldownUntil = prefs(app).getLong(KEY_COOLDOWN_UNTIL, 0L)
        return evaluateSendRateLimit(timestamps, cooldownUntil, now)
    }

    @Synchronized
    fun sendInvite(context: Context, rawPhoneNumber: String): SendInviteResult {
        val app = context.applicationContext
        val normalized = Prefs.normalizePhoneNumber(rawPhoneNumber)
        if (!Prefs.isValidPhoneNumber(normalized)) {
            return SendInviteResult.Error("Enter a valid phone number (digits, optional leading +)")
        }
        if (!hasSendSmsPermission(app)) {
            return SendInviteResult.Error("Grant SMS permission first")
        }

        val now = System.currentTimeMillis()
        val existingTimestamps = loadSendTimestamps(app)
        val cooldownUntil = prefs(app).getLong(KEY_COOLDOWN_UNTIL, 0L)
        val decision = evaluateSendRateLimit(existingTimestamps, cooldownUntil, now)
        if (!decision.allowed) {
            return SendInviteResult.RateLimited(decision)
        }

        val code = generateCode()
        val inviteText = buildInviteMessage(code)
        val sendError = SmsAlerts.sendDirectSms(app, normalized, inviteText)
        if (sendError != null) {
            return SendInviteResult.Error("Could not send invite: $sendError")
        }

        val (updatedTimestamps, nextCooldownUntil) = recordSendTimestamp(existingTimestamps, now)
        saveSendState(app, updatedTimestamps, nextCooldownUntil)
        prefs(app).edit {
            putString(KEY_PENDING_PHONE, normalized)
            putString(KEY_PENDING_CODE, code)
            putLong(KEY_PENDING_CREATED_AT, now)
            putLong(KEY_PENDING_EXPIRES_AT, now + CODE_EXPIRY_MS)
            putInt(KEY_PENDING_WRONG_ATTEMPTS, 0)
        }

        val remainingAfter = (MAX_SENDS_BEFORE_COOLDOWN - updatedTimestamps.size).coerceAtLeast(0)
        Log.i(TAG, "Verification invite sent to $normalized ($remainingAfter send(s) remaining before cooldown)")
        PeerLink.note(app, "Verification invite sent to $normalized")
        notifyUpdated(app, verifiedNumber = null, autoVerified = false)
        return SendInviteResult.Sent(normalized, remainingAfter)
    }

    @Synchronized
    fun verifyCodeManually(context: Context, enteredCode: String): VerifyResult {
        val app = context.applicationContext
        val p = prefs(app)
        val phone = p.getString(KEY_PENDING_PHONE, "") ?: ""
        val code = p.getString(KEY_PENDING_CODE, "") ?: ""
        val expiresAt = p.getLong(KEY_PENDING_EXPIRES_AT, 0L)
        if (phone.isEmpty() || code.isEmpty()) {
            return VerifyResult.NoPending
        }
        val now = System.currentTimeMillis()
        if ((expiresAt <= 0L) || (now >= expiresAt)) {
            clearPendingOnly(app)
            notifyUpdated(app, verifiedNumber = null, autoVerified = false)
            return VerifyResult.Expired
        }

        val cleaned = normalizeCodeInput(enteredCode)
        if (cleaned == code) {
            completeVerification(app, phone, autoVerified = false)
            return VerifyResult.Verified(phone)
        }

        val wrong = p.getInt(KEY_PENDING_WRONG_ATTEMPTS, 0) + 1
        if (wrong >= MAX_VERIFY_ATTEMPTS) {
            clearPendingOnly(app)
            notifyUpdated(app, verifiedNumber = null, autoVerified = false)
            return VerifyResult.TooManyWrongAttempts
        }
        p.edit { putInt(KEY_PENDING_WRONG_ATTEMPTS, wrong) }
        return VerifyResult.WrongCode(MAX_VERIFY_ATTEMPTS - wrong)
    }

    /**
     * Called by [SmsVerificationReceiver] when an incoming SMS arrives while a verification
     * challenge is active. Automatically verifies and saves the number if both sender and 6-digit
     * code match.
     */
    @Synchronized
    fun tryAutoVerifyFromIncomingSms(
        context: Context,
        sender: String,
        body: String,
    ): Boolean {
        val app = context.applicationContext
        val pending = getPending(app) ?: return false
        if (!phoneNumbersMatch(sender, pending.phoneNumber)) return false
        if (!containsVerificationCode(body, pending.code)) return false

        completeVerification(app, pending.phoneNumber, autoVerified = true)
        return true
    }

    /** Cancels any pending challenge without resetting send rate-limit history or cooldown. */
    @Synchronized
    fun cancelPending(context: Context) {
        val app = context.applicationContext
        clearPendingOnly(app)
        notifyUpdated(app, verifiedNumber = null, autoVerified = false)
    }

    private fun completeVerification(app: Context, verifiedNumber: String, autoVerified: Boolean) {
        clearPendingOnly(app)
        Prefs.setSmsPhoneNumber(app, verifiedNumber)
        WatcherMessages.syncConfig(app)
        DailyStatusWorker.syncSchedule(app)
        WeeklySummaryWorker.syncSchedule(app)
        val how = if (autoVerified) "auto-verified via SMS reply" else "verified by code"
        Log.i(TAG, "Alert phone number $verifiedNumber $how")
        PeerLink.note(app, "Alert phone number $verifiedNumber $how")
        notifyUpdated(app, verifiedNumber = verifiedNumber, autoVerified = autoVerified)
    }

    private fun clearPendingOnly(app: Context) {
        prefs(app).edit {
            remove(KEY_PENDING_PHONE)
            remove(KEY_PENDING_CODE)
            remove(KEY_PENDING_CREATED_AT)
            remove(KEY_PENDING_EXPIRES_AT)
            remove(KEY_PENDING_WRONG_ATTEMPTS)
        }
    }

    private fun loadSendTimestamps(app: Context): List<Long> {
        val raw = prefs(app).getString(KEY_SEND_TIMESTAMPS, "[]") ?: "[]"
        val out = mutableListOf<Long>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val t = arr.optLong(i, 0L)
                if (t > 0L) out.add(t)
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun saveSendState(app: Context, timestamps: List<Long>, cooldownUntil: Long) {
        val arr = JSONArray()
        for (t in timestamps) arr.put(t)
        prefs(app).edit {
            putString(KEY_SEND_TIMESTAMPS, arr.toString())
            putLong(KEY_COOLDOWN_UNTIL, cooldownUntil)
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun notifyUpdated(app: Context, verifiedNumber: String?, autoVerified: Boolean) {
        Handler(Looper.getMainLooper()).post {
            val intent = Intent(ACTION_VERIFICATION_UPDATED)
                .setPackage(app.packageName)
                .putExtra(EXTRA_AUTO_VERIFIED, autoVerified)
            if (verifiedNumber != null) {
                intent.putExtra(EXTRA_VERIFIED_NUMBER, verifiedNumber)
            }
            app.sendBroadcast(intent)
        }
    }
}
