package com.xaxaxax.moonclicker.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryThermalGuardTest {

    private val defaultConfig = GuardConfig(enabled = true, lowBatteryPercent = 15, overheatTempC = 45)

    @Test
    fun `low battery while discharging triggers auto pause and charging resumes`() {
        val guard = BatteryThermalGuard()
        val pause = guard.evaluate(
            config = defaultConfig,
            sample = BatteryThermalSample(batteryPercent = 14, isCharging = false, tempTenthsC = 340),
            isAnyScriptRunning = true,
            isAnyScriptPaused = false,
        )
        assertTrue(pause is GuardDecision.AutoPause)
        assertEquals(ProtectionReason.LOW_BATTERY, (pause as GuardDecision.AutoPause).reason)
        assertTrue(guard.isAutoPaused)

        // 仍在 16%（未过 +5% 回差）且未充电：保持暂停，不抖动
        val hold = guard.evaluate(
            config = defaultConfig,
            sample = BatteryThermalSample(batteryPercent = 16, isCharging = false, tempTenthsC = 340),
            isAnyScriptRunning = true,
            isAnyScriptPaused = true,
        )
        assertEquals(GuardDecision.None, hold)

        // 接通充电后自动恢复
        val resume = guard.evaluate(
            config = defaultConfig,
            sample = BatteryThermalSample(batteryPercent = 16, isCharging = true, tempTenthsC = 340),
            isAnyScriptRunning = true,
            isAnyScriptPaused = true,
        )
        assertTrue(resume is GuardDecision.AutoResume)
        assertFalse(guard.isAutoPaused)
    }

    @Test
    fun `low battery while charging does not pause`() {
        val guard = BatteryThermalGuard()
        val decision = guard.evaluate(
            config = defaultConfig,
            sample = BatteryThermalSample(batteryPercent = 10, isCharging = true, tempTenthsC = 350),
            isAnyScriptRunning = true,
            isAnyScriptPaused = false,
        )
        assertEquals(GuardDecision.None, decision)
    }

    @Test
    fun `overheat pauses even when charging and requires 3C hysteresis to resume`() {
        val guard = BatteryThermalGuard()
        val pause = guard.evaluate(
            config = defaultConfig,
            sample = BatteryThermalSample(batteryPercent = 80, isCharging = true, tempTenthsC = 455),
            isAnyScriptRunning = true,
            isAnyScriptPaused = false,
        )
        assertTrue(pause is GuardDecision.AutoPause)
        assertEquals(ProtectionReason.OVERHEAT, (pause as GuardDecision.AutoPause).reason)

        // 降到 43.0°C（未低于 45 - 3 = 42.0°C）时不恢复
        assertEquals(
            GuardDecision.None,
            guard.evaluate(
                config = defaultConfig,
                sample = BatteryThermalSample(batteryPercent = 80, isCharging = true, tempTenthsC = 430),
                isAnyScriptRunning = true,
                isAnyScriptPaused = true,
            ),
        )

        // 降到 42.0°C 自动恢复
        val resume = guard.evaluate(
            config = defaultConfig,
            sample = BatteryThermalSample(batteryPercent = 80, isCharging = true, tempTenthsC = 420),
            isAnyScriptRunning = true,
            isAnyScriptPaused = true,
        )
        assertTrue(resume is GuardDecision.AutoResume)
    }

    @Test
    fun `combined low battery and overheat reports combined reason`() {
        val guard = BatteryThermalGuard()
        val pause = guard.evaluate(
            config = defaultConfig,
            sample = BatteryThermalSample(batteryPercent = 12, isCharging = false, tempTenthsC = 470),
            isAnyScriptRunning = true,
            isAnyScriptPaused = false,
        )
        assertTrue(pause is GuardDecision.AutoPause)
        assertEquals(ProtectionReason.LOW_BATTERY_AND_OVERHEAT, (pause as GuardDecision.AutoPause).reason)
    }

    @Test
    fun `manual pause is never auto resumed by guard`() {
        val guard = BatteryThermalGuard()
        val decision = guard.evaluate(
            config = defaultConfig,
            sample = BatteryThermalSample(batteryPercent = 90, isCharging = true, tempTenthsC = 310),
            isAnyScriptRunning = true,
            isAnyScriptPaused = true,
        )
        assertEquals(GuardDecision.None, decision)
    }

    @Test
    fun `disabled guard always returns none and clears state`() {
        val guard = BatteryThermalGuard()
        guard.evaluate(
            config = defaultConfig,
            sample = BatteryThermalSample(batteryPercent = 10, isCharging = false, tempTenthsC = 480),
            isAnyScriptRunning = true,
            isAnyScriptPaused = false,
        )
        assertTrue(guard.isAutoPaused)
        val decision = guard.evaluate(
            config = defaultConfig.copy(enabled = false),
            sample = BatteryThermalSample(batteryPercent = 10, isCharging = false, tempTenthsC = 480),
            isAnyScriptRunning = true,
            isAnyScriptPaused = true,
        )
        assertEquals(GuardDecision.None, decision)
        assertFalse(guard.isAutoPaused)
    }
}
