package com.takeabreak.controller

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeChangeMonitorTest {

    private val baseWall = 1_700_000_000_000L
    private val baseElapsed = 100_000L
    private val baseTz = "America/Los_Angeles"
    private val baseOffset = -8 * 3600 * 1000

    @Test
    fun initialCheckAnchorsWithoutAlert() {
        val eval = TimeChangeMonitor.evaluate(
            anchor = null,
            wallNow = baseWall,
            elapsedNow = baseElapsed,
            bootCount = 5,
            tzId = baseTz,
            tzOffsetMs = baseOffset,
            autoTimeEnabled = true,
            autoTimeZoneEnabled = true,
        )
        assertNull(eval.alertMessage)
        assertTrue(eval.shouldReanchor)
    }

    @Test
    fun smallNtpDriftIsIgnored() {
        val anchor = TimeChangeMonitor.Anchor(baseWall, baseElapsed, 5, baseTz, baseOffset)
        val eval = TimeChangeMonitor.evaluate(
            anchor = anchor,
            wallNow = baseWall + 60_000L + 5_000L, // +5s drift after 1 min
            elapsedNow = baseElapsed + 60_000L,
            bootCount = 5,
            tzId = baseTz,
            tzOffsetMs = baseOffset,
            autoTimeEnabled = true,
            autoTimeZoneEnabled = true,
        )
        assertNull(eval.alertMessage)
        assertFalse(eval.shouldReanchor)
    }

    @Test
    fun forwardJumpExceedingThresholdTriggersAlert() {
        val anchor = TimeChangeMonitor.Anchor(baseWall, baseElapsed, 5, baseTz, baseOffset)
        val eval = TimeChangeMonitor.evaluate(
            anchor = anchor,
            wallNow = baseWall + 10_000L + (24 * 60 * 60_000L), // jumped +1 day
            elapsedNow = baseElapsed + 10_000L,
            bootCount = 5,
            tzId = baseTz,
            tzOffsetMs = baseOffset,
            autoTimeEnabled = false,
            autoTimeZoneEnabled = true,
        )
        assertNotNull(eval.alertMessage)
        assertTrue(eval.alertMessage!!.contains("+1d"))
        assertTrue(eval.alertMessage!!.contains("automatic time is OFF"))
        assertTrue(eval.shouldReanchor)
    }

    @Test
    fun incrementalSmallNudgesDoNotResetAnchorAndGetCaught() {
        val anchor = TimeChangeMonitor.Anchor(baseWall, baseElapsed, 5, baseTz, baseOffset)
        // First nudge: +70s (under 2m threshold, but over 15s reanchor ceiling -> anchor kept!)
        val first = TimeChangeMonitor.evaluate(
            anchor = anchor,
            wallNow = baseWall + 5_000L + 70_000L,
            elapsedNow = baseElapsed + 5_000L,
            bootCount = 5,
            tzId = baseTz,
            tzOffsetMs = baseOffset,
            autoTimeEnabled = false,
            autoTimeZoneEnabled = true,
        )
        assertNull(first.alertMessage)
        assertFalse(first.shouldReanchor)

        // Second nudge: another +70s -> total +140s >= 2m -> caught!
        val second = TimeChangeMonitor.evaluate(
            anchor = anchor,
            wallNow = baseWall + 10_000L + 140_000L,
            elapsedNow = baseElapsed + 10_000L,
            bootCount = 5,
            tzId = baseTz,
            tzOffsetMs = baseOffset,
            autoTimeEnabled = false,
            autoTimeZoneEnabled = true,
        )
        assertNotNull(second.alertMessage)
        assertTrue(second.shouldReanchor)
    }

    @Test
    fun dstTransitionSameTimezoneIdDoesNotAlert() {
        val anchor = TimeChangeMonitor.Anchor(baseWall, baseElapsed, 5, baseTz, baseOffset)
        val eval = TimeChangeMonitor.evaluate(
            anchor = anchor,
            wallNow = baseWall + 60_000L,
            elapsedNow = baseElapsed + 60_000L,
            bootCount = 5,
            tzId = baseTz, // same ID
            tzOffsetMs = -7 * 3600 * 1000, // DST offset changed by +1h
            autoTimeEnabled = true,
            autoTimeZoneEnabled = true,
        )
        assertNull(eval.alertMessage)
        assertTrue(eval.shouldReanchor)
    }

    @Test
    fun timezoneChangeWithOffsetShiftAlerts() {
        val anchor = TimeChangeMonitor.Anchor(baseWall, baseElapsed, 5, baseTz, baseOffset)
        val eval = TimeChangeMonitor.evaluate(
            anchor = anchor,
            wallNow = baseWall + 5_000L,
            elapsedNow = baseElapsed + 5_000L,
            bootCount = 5,
            tzId = "Pacific/Auckland",
            tzOffsetMs = 13 * 3600 * 1000,
            autoTimeEnabled = true,
            autoTimeZoneEnabled = false,
        )
        assertNotNull(eval.alertMessage)
        assertTrue(eval.alertMessage!!.contains("Pacific/Auckland"))
        assertTrue(eval.alertMessage!!.contains("automatic time zone is OFF"))
        assertTrue(eval.shouldReanchor)
    }

    @Test
    fun rebootForwardIsAllowedButBackwardAlerts() {
        val anchor = TimeChangeMonitor.Anchor(baseWall, baseElapsed, 5, baseTz, baseOffset)
        val forward = TimeChangeMonitor.evaluate(
            anchor = anchor,
            wallNow = baseWall + 3_600_000L, // phone powered off 1 hour
            elapsedNow = 5_000L, // elapsed reset on reboot
            bootCount = 6,
            tzId = baseTz,
            tzOffsetMs = baseOffset,
            autoTimeEnabled = true,
            autoTimeZoneEnabled = true,
        )
        assertNull(forward.alertMessage)
        assertTrue(forward.shouldReanchor)

        val backward = TimeChangeMonitor.evaluate(
            anchor = anchor,
            wallNow = baseWall - 3_600_000L, // clock turned back 1 hour across reboot
            elapsedNow = 5_000L,
            bootCount = 6,
            tzId = baseTz,
            tzOffsetMs = baseOffset,
            autoTimeEnabled = false,
            autoTimeZoneEnabled = true,
        )
        assertNotNull(backward.alertMessage)
        assertTrue(backward.alertMessage!!.contains("backward"))
    }
}
