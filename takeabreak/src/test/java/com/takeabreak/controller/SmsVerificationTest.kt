package com.takeabreak.controller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class SmsVerificationTest {

    @Test
    fun generatedCodeIsSixDigitsWithoutLeadingZero() {
        val rng = SecureRandom()
        repeat(50) {
            val code = SmsVerification.generateCode(rng)
            assertEquals(SmsVerification.CODE_LENGTH, code.length)
            assertTrue(code.all { it.isDigit() })
            assertTrue(code.toInt() in 100_000..999_999)
        }
    }

    @Test
    fun inviteMessageIsWelcomingAndIncludesCodeAndReplyInstructions() {
        val code = "482913"
        val msg = SmsVerification.buildInviteMessage(code)
        assertTrue(msg.contains(code))
        assertTrue(msg.contains("accountability partner", ignoreCase = true))
        assertTrue(msg.contains("reply", ignoreCase = true))
        assertTrue(msg.contains("ignore", ignoreCase = true))
    }

    @Test
    fun rateLimitEnforcesShortSpacingThenLongCooldownAfterThreeSends() {
        val t0 = 1_700_000_000_000L
        var timestamps = emptyList<Long>()
        var cooldownUntil = 0L

        // Before any send: allowed with 3 attempts remaining.
        val beforeFirst = SmsVerification.evaluateSendRateLimit(timestamps, cooldownUntil, t0)
        assertTrue(beforeFirst.allowed)
        assertEquals(3, beforeFirst.attemptsRemaining)
        assertNull(beforeFirst.reason)

        // Send 1 at t0
        val after1 = SmsVerification.recordSendTimestamp(timestamps, t0)
        timestamps = after1.first
        cooldownUntil = after1.second
        assertEquals(0L, cooldownUntil)

        // 10 seconds later -> blocked by 60s spacing
        val tooSoon = SmsVerification.evaluateSendRateLimit(timestamps, cooldownUntil, t0 + 10_000L)
        assertFalse(tooSoon.allowed)
        assertFalse(tooSoon.isLongCooldown)
        assertEquals(50_000L, tooSoon.waitMs)
        assertEquals(2, tooSoon.attemptsRemaining)
        assertNotNull(tooSoon.reason)

        // 60 seconds later -> allowed for send 2
        val t1 = t0 + SmsVerification.RESEND_SPACING_MS
        val beforeSecond = SmsVerification.evaluateSendRateLimit(timestamps, cooldownUntil, t1)
        assertTrue(beforeSecond.allowed)
        assertEquals(2, beforeSecond.attemptsRemaining)
        val after2 = SmsVerification.recordSendTimestamp(timestamps, t1)
        timestamps = after2.first
        cooldownUntil = after2.second
        assertEquals(0L, cooldownUntil)

        // 60 seconds later -> allowed for send 3 (last before long cooldown)
        val t2 = t1 + SmsVerification.RESEND_SPACING_MS
        val beforeThird = SmsVerification.evaluateSendRateLimit(timestamps, cooldownUntil, t2)
        assertTrue(beforeThird.allowed)
        assertEquals(1, beforeThird.attemptsRemaining)
        val after3 = SmsVerification.recordSendTimestamp(timestamps, t2)
        timestamps = after3.first
        cooldownUntil = after3.second
        assertEquals(t2 + SmsVerification.LONG_COOLDOWN_MS, cooldownUntil)

        // 2 minutes after send 3 -> blocked by 6-hour long cooldown
        val duringCooldown = SmsVerification.evaluateSendRateLimit(
            timestamps,
            cooldownUntil,
            t2 + 120_000L,
        )
        assertFalse(duringCooldown.allowed)
        assertTrue(duringCooldown.isLongCooldown)
        assertEquals(0, duringCooldown.attemptsRemaining)
        assertTrue(duringCooldown.waitMs > 5 * 60 * 60_000L)

        // After 6-hour cooldown expires -> allowed again with full 3 attempts
        val afterCooldown = SmsVerification.evaluateSendRateLimit(
            timestamps,
            cooldownUntil,
            t2 + SmsVerification.LONG_COOLDOWN_MS,
        )
        assertTrue(afterCooldown.allowed)
        assertEquals(3, afterCooldown.attemptsRemaining)
    }

    @Test
    fun phoneNumbersMatchHandlesCountryCodesAndTrunkZeros() {
        assertTrue(SmsVerification.phoneNumbersMatch("+15551234567", "+15551234567"))
        assertTrue(SmsVerification.phoneNumbersMatch("+15551234567", "555-123-4567"))
        assertTrue(SmsVerification.phoneNumbersMatch("1 (555) 123-4567", "+15551234567"))
        assertTrue(SmsVerification.phoneNumbersMatch("+447700900123", "07700 900123"))

        assertFalse(SmsVerification.phoneNumbersMatch("+15551234567", "+15551234568"))
        assertFalse(SmsVerification.phoneNumbersMatch("+15551234567", "12345"))
        assertFalse(SmsVerification.phoneNumbersMatch("", "+15551234567"))
    }

    @Test
    fun containsVerificationCodeExtractsStandaloneCodeFromReplies() {
        val code = "482913"
        assertTrue(SmsVerification.containsVerificationCode("482913", code))
        assertTrue(SmsVerification.containsVerificationCode("482 913", code))
        assertTrue(SmsVerification.containsVerificationCode("482-913", code))
        assertTrue(SmsVerification.containsVerificationCode("Sure thing! Code is 482913.", code))

        assertFalse(SmsVerification.containsVerificationCode("482914", code))
        assertFalse(SmsVerification.containsVerificationCode("14829130", code))
        assertFalse(SmsVerification.containsVerificationCode("9482913", code))
        assertFalse(SmsVerification.containsVerificationCode("4829139", code))
        assertFalse(SmsVerification.containsVerificationCode("No code here", code))
    }

    @Test
    fun formatDurationProducesReadableStrings() {
        assertEquals("45s", SmsVerification.formatDuration(45_000L))
        assertEquals("5m", SmsVerification.formatDuration(5 * 60_000L))
        assertEquals("6h", SmsVerification.formatDuration(6 * 60 * 60_000L))
        assertEquals("5h 30m", SmsVerification.formatDuration((5 * 60 + 30) * 60_000L))
    }
}
