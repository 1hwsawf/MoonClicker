package com.xaxaxax.moonclicker.permission

import com.xaxaxax.moonclicker.backend.AccessibilityHealthState
import com.xaxaxax.moonclicker.backend.ChannelHealthSnapshot
import com.xaxaxax.moonclicker.backend.ChannelProbeState
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.notification.BatteryThermalGuard
import com.xaxaxax.moonclicker.notification.BatteryThermalSample
import com.xaxaxax.moonclicker.notification.GuardConfig
import com.xaxaxax.moonclicker.notification.GuardDecision
import com.xaxaxax.moonclicker.notification.ProtectionReason
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemHealthEvaluatorTest {

    private fun channelSnapshot(
        preferred: WorkMode = WorkMode.SHIZUKU,
        active: WorkMode = preferred,
        degraded: Boolean = active != preferred,
        shizukuOk: Boolean = true,
        rootOk: Boolean = false,
        a11yOk: Boolean = false,
    ) = ChannelHealthSnapshot(
        preferredMode = preferred,
        activeMode = active,
        isDegraded = degraded,
        heartbeatRunning = true,
        consecutiveFailures = 0,
        failoverCount = if (degraded) 1 else 0,
        recoveryCount = 0,
        lastProbeAtMs = 1_700_000_000_000L,
        lastEvent = if (degraded) "failover:${preferred.name}->${active.name}" else "healthy:${active.name}",
        channelStates = mapOf(
            WorkMode.SHIZUKU to ChannelProbeState(WorkMode.SHIZUKU, shizukuOk, if (shizukuOk) "ok" else "unhealthy", 1_700_000_000_000L),
            WorkMode.ROOT to ChannelProbeState(WorkMode.ROOT, rootOk, if (rootOk) "ok" else "unhealthy", 1_700_000_000_000L),
            WorkMode.ACCESSIBILITY to ChannelProbeState(WorkMode.ACCESSIBILITY, a11yOk, if (a11yOk) "ok" else "unhealthy", 1_700_000_000_000L),
        ),
    )

    private fun normalPowerThermal(
        autoPausedReason: ProtectionReason? = null,
        batteryPercent: Int = 82,
        tempC: Double? = 34.5,
    ) = DevicePowerThermalStatus(
        batteryPercent = batteryPercent,
        isCharging = false,
        temperatureC = tempC,
        protectionEnabled = true,
        lowBatteryThresholdPercent = 15,
        overheatThresholdC = 45,
        autoPausedReason = autoPausedReason,
        lastUpdatedAtMs = 1_700_000_000_000L,
    )

    @Test
    fun `healthy shizuku channel and permissions report executable`() {
        val snap = SystemHealthEvaluator.evaluate(
            SystemHealthInput(
                permissionSnapshot = HealthSnapshot(
                    workMode = WorkMode.SHIZUKU,
                    shizukuStatus = ShizukuConnectionStatus.CONNECTED,
                    rootAvailable = false,
                    accessibilityConnected = true,
                    hasOverlayPermission = true,
                    hasNotificationPermission = true,
                    isIgnoringBatteryOptimizations = true,
                    manufacturer = "Xiaomi",
                ),
                channelHealth = channelSnapshot(preferred = WorkMode.SHIZUKU, shizukuOk = true, a11yOk = true),
                accessibilityState = AccessibilityHealthState.CONNECTED,
                powerThermal = normalPowerThermal(),
                collectedAtMs = 1_700_000_000_000L,
            ),
        )

        assertTrue(snap.canExecuteScripts)
        assertTrue(snap.blockingIssues.isEmpty())
        assertEquals(100, snap.permissionReport.scorePercent)
        assertFalse(snap.isDegraded)

        val text = SystemHealthFormatter.formatText(snap)
        assertTrue(text.contains("canExecuteScripts=true"))
        assertTrue(text.contains("preferredMode=SHIZUKU"))
        assertTrue(text.contains("battery=82%"))
        assertTrue(text.contains("temp=34.5C"))

        val json = SystemHealthFormatter.toJson(snap)
        assertTrue(json["canExecuteScripts"]!!.jsonPrimitive.boolean)
        assertEquals("SHIZUKU", json["activeMode"]!!.jsonPrimitive.content)
        assertEquals(82, json["powerThermal"]!!.jsonObject["batteryPercent"]!!.jsonPrimitive.int)
        assertEquals("NONE", json["powerThermal"]!!.jsonObject["autoPausedReason"]!!.jsonPrimitive.content)
    }

    @Test
    fun `disconnected shizuku and overheat auto-pause both surface as blocking issues`() {
        val snap = SystemHealthEvaluator.evaluate(
            SystemHealthInput(
                permissionSnapshot = HealthSnapshot(
                    workMode = WorkMode.SHIZUKU,
                    shizukuStatus = ShizukuConnectionStatus.DISCONNECTED,
                    rootAvailable = false,
                    accessibilityConnected = false,
                    hasOverlayPermission = false,
                    hasNotificationPermission = false,
                    isIgnoringBatteryOptimizations = false,
                ),
                channelHealth = channelSnapshot(preferred = WorkMode.SHIZUKU, shizukuOk = false),
                accessibilityState = AccessibilityHealthState.NOT_ENABLED,
                powerThermal = normalPowerThermal(autoPausedReason = ProtectionReason.OVERHEAT, batteryPercent = 40, tempC = 46.2),
            ),
        )

        assertFalse(snap.canExecuteScripts)
        assertEquals(2, snap.blockingIssues.size)
        assertTrue(snap.blockingIssues.any { it.contains("Shizuku") })
        assertTrue(snap.blockingIssues.any { it.contains("过热保护") })
        val json = SystemHealthFormatter.toJson(snap)
        assertFalse(json["canExecuteScripts"]!!.jsonPrimitive.boolean)
        assertEquals(2, json["blockingIssues"]!!.jsonArray.size)
        assertEquals("OVERHEAT", json["powerThermal"]!!.jsonObject["autoPausedReason"]!!.jsonPrimitive.content)
    }

    @Test
    fun `accessibility zombie state blocks execution with explicit diagnostic`() {
        val snap = SystemHealthEvaluator.evaluate(
            SystemHealthInput(
                permissionSnapshot = HealthSnapshot(
                    workMode = WorkMode.ACCESSIBILITY,
                    shizukuStatus = ShizukuConnectionStatus.NOT_INSTALLED,
                    rootAvailable = false,
                    accessibilityConnected = false,
                    hasOverlayPermission = true,
                    hasNotificationPermission = true,
                    isIgnoringBatteryOptimizations = true,
                ),
                channelHealth = channelSnapshot(preferred = WorkMode.ACCESSIBILITY, shizukuOk = false, a11yOk = false),
                accessibilityState = AccessibilityHealthState.DISCONNECTED_ZOMBIE,
                powerThermal = normalPowerThermal(),
            ),
        )

        assertFalse(snap.canExecuteScripts)
        assertTrue(snap.blockingIssues.any { it.contains("DISCONNECTED_ZOMBIE") })
    }

    @Test
    fun `degraded failover to healthy root channel still allows execution`() {
        val snap = SystemHealthEvaluator.evaluate(
            SystemHealthInput(
                permissionSnapshot = HealthSnapshot(
                    workMode = WorkMode.SHIZUKU,
                    shizukuStatus = ShizukuConnectionStatus.DISCONNECTED,
                    rootAvailable = true,
                    accessibilityConnected = false,
                    hasOverlayPermission = true,
                    hasNotificationPermission = true,
                    isIgnoringBatteryOptimizations = true,
                ),
                channelHealth = channelSnapshot(
                    preferred = WorkMode.SHIZUKU,
                    active = WorkMode.ROOT,
                    degraded = true,
                    shizukuOk = false,
                    rootOk = true,
                ),
                accessibilityState = AccessibilityHealthState.NOT_ENABLED,
                powerThermal = normalPowerThermal(),
            ),
        )

        assertTrue(snap.isDegraded)
        assertEquals(WorkMode.SHIZUKU, snap.workMode)
        assertEquals(WorkMode.ROOT, snap.activeMode)
        assertTrue(snap.canExecuteScripts)
        assertTrue(snap.blockingIssues.isEmpty())
    }

    @Test
    fun `BatteryThermalGuard publishes live snapshot across auto-pause and auto-resume`() {
        val guard = BatteryThermalGuard()
        val cfg = GuardConfig(enabled = true, lowBatteryPercent = 15, overheatTempC = 45)

        val pause = guard.evaluate(
            config = cfg,
            sample = BatteryThermalSample(batteryPercent = 12, isCharging = false, tempTenthsC = 360),
            isAnyScriptRunning = true,
            isAnyScriptPaused = false,
        )
        assertTrue(pause is GuardDecision.AutoPause)
        assertEquals(ProtectionReason.LOW_BATTERY, guard.latestSnapshot.autoPausedReason)
        assertEquals(12, guard.latestSnapshot.sample.batteryPercent)
        assertEquals(36.0, guard.latestSnapshot.sample.temperatureC)
        assertTrue(guard.latestSnapshot.lastDecisionSummary!!.contains("低电量保护"))

        val resume = guard.evaluate(
            config = cfg,
            sample = BatteryThermalSample(batteryPercent = 25, isCharging = true, tempTenthsC = 350),
            isAnyScriptRunning = true,
            isAnyScriptPaused = true,
        )
        assertTrue(resume is GuardDecision.AutoResume)
        assertNull(guard.latestSnapshot.autoPausedReason)
        assertTrue(guard.latestSnapshot.sample.isCharging)
    }
}
