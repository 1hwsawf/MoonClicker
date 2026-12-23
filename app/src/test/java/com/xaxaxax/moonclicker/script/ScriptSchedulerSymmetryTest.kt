package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptSchedulerSymmetryTest {

    @Test
    fun `scheduled start arms maxDuration autoStopAtMs and triggers stop when duration elapses`() {
        val t0 = 1_700_000_000_000L
        val normalized = ScriptScheduler.normalizeSchedule(
            ScriptSchedule(
                scriptId = "farm",
                enabled = true,
                mode = ScheduleMode.CRON,
                cronExpression = "0 * * * *",
                repeat = true,
                maxDurationMinutes = 10,
            ),
            nowMs = t0,
        )
        assertTrue(normalized.nextTriggerAtMs > t0)
        assertEquals(0L, normalized.autoStopAtMs)

        // 到达启动时间
        val startTime = normalized.nextTriggerAtMs
        val startDecision = ScriptScheduler.evaluateTick(normalized, startTime)
        assertTrue(startDecision.shouldStart)
        assertFalse(startDecision.shouldStop)
        assertEquals(startTime + 10 * 60_000L, startDecision.updatedSchedule.autoStopAtMs)

        // 到达最长运行时长截止时间 -> 自动停止
        val stopDecision = ScriptScheduler.evaluateTick(
            startDecision.updatedSchedule,
            startTime + 10 * 60_000L,
        )
        assertTrue(stopDecision.shouldStop)
        assertNotNull(stopDecision.stopReason)
        assertEquals(0L, stopDecision.updatedSchedule.autoStopAtMs)
    }

    @Test
    fun `scheduled stop cron triggers stop and disables itself when non-repeating`() {
        val t0 = 1_700_000_000_000L
        val normalized = ScriptScheduler.normalizeSchedule(
            ScriptSchedule(
                scriptId = "night-run",
                enabled = false,
                mode = ScheduleMode.CRON,
                cronExpression = "0 8 * * *",
                repeat = false,
                stopEnabled = true,
                stopCronExpression = "*/15 * * * *",
            ),
            nowMs = t0,
        )
        assertTrue(normalized.stopEnabled)
        assertTrue(normalized.nextStopAtMs > t0)
        assertEquals(normalized.nextStopAtMs, normalized.earliestPendingAlarmMs())

        val stopDecision = ScriptScheduler.evaluateTick(normalized, normalized.nextStopAtMs)
        assertTrue(stopDecision.shouldStop)
        assertFalse(stopDecision.shouldStart)
        assertFalse(stopDecision.updatedSchedule.stopEnabled)
        assertEquals(0L, stopDecision.updatedSchedule.nextStopAtMs)
    }

    @Test
    fun `earliestPendingAlarmMs picks earliest across start stop and autoStop`() {
        val schedule = ScriptSchedule(
            scriptId = "combo",
            enabled = true,
            nextTriggerAtMs = 5_000L,
            stopEnabled = true,
            nextStopAtMs = 3_000L,
            autoStopAtMs = 2_000L,
        )
        assertEquals(2_000L, schedule.earliestPendingAlarmMs())
    }

    @Test
    fun `event triggers match wifi bluetooth and power independently of cron enabled`() {
        val schedule = ScriptSchedule(
            scriptId = "event_bot",
            enabled = false,
            triggerOnWifiConnected = true,
            triggerOnBluetoothConnected = false,
            triggerOnPowerConnected = true,
        )
        assertTrue(schedule.hasEventTriggers)
        assertTrue(schedule.matchesEvent(ScheduleSystemEvent.WIFI_CONNECTED))
        assertFalse(schedule.matchesEvent(ScheduleSystemEvent.BLUETOOTH_CONNECTED))
        assertTrue(schedule.matchesEvent(ScheduleSystemEvent.POWER_CONNECTED))
    }
}
