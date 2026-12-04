package com.takeabreak.controller

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

/**
 * Automatically verifies a pending accountability-partner phone number when that recipient
 * replies to the invite text with the 6-digit verification code.
 *
 * Privacy guarantee: returns immediately without inspecting message content whenever no
 * verification challenge is active, and never logs or persists incoming SMS bodies.
 */
class SmsVerificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (!SmsVerification.hasActivePending(context)) return

        val parts = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        } catch (_: Exception) {
            null
        } ?: return
        if (parts.isEmpty()) return

        val bySender = LinkedHashMap<String, StringBuilder>()
        for (sms in parts) {
            val sender = sms?.displayOriginatingAddress ?: sms?.originatingAddress ?: continue
            val body = sms.displayMessageBody ?: sms.messageBody ?: ""
            bySender.getOrPut(sender) { StringBuilder() }.append(body)
        }

        for ((sender, body) in bySender) {
            if (SmsVerification.tryAutoVerifyFromIncomingSms(context, sender, body.toString())) {
                return
            }
        }
    }
}
