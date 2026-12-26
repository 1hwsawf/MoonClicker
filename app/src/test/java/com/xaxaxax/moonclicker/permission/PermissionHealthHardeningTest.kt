package com.xaxaxax.moonclicker.permission

import com.xaxaxax.moonclicker.backend.AccessibilityHealthState
import com.xaxaxax.moonclicker.backend.ChannelHealthSnapshot
import com.xaxaxax.moonclicker.backend.ChannelProbeState
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AUD-B43 契约单测：
 * 1. 验证 KeepAliveHealthChecker 对 6 种 ShizukuConnectionStatus 的精细化分级、文案与修复动作；
 * 2. 验证小米 / HyperOS 保活指引包含「USB 调试（安全设置）」与 Shizuku 自启动提示；
 * 3. 验证 SystemHealthEvaluator 针对不同 Shizuku 状态的精准阻塞原因诊断与兼容性。
 */
class PermissionHealthHardeningTest {

    private fun baseSnapshot(
        shizukuStatus: ShizukuConnectionStatus,
        manufacturer: String = "Xiaomi",
    ): HealthSnapshot = HealthSnapshot(
        workMode = WorkMode.SHIZUKU,
        shizukuStatus = shizukuStatus,
        rootAvailable = false,
        accessibilityConnected = true,
        hasOverlayPermission = true,
        hasNotificationPermission = true,
        isIgnoringBatteryOptimizations = true,
        manufacturer = manufacturer,
    )

    private fun shizukuChannelSnapshot(ok: Boolean) = ChannelHealthSnapshot(
        preferredMode = WorkMode.SHIZUKU,
        activeMode = WorkMode.SHIZUKU,
        isDegraded = false,
        heartbeatRunning = true,
        consecutiveFailures = 0,
        failoverCount = 0,
        recoveryCount = 0,
        lastProbeAtMs = 1_700_000_000_000L,
        lastEvent = if (ok) "healthy:SHIZUKU" else "unhealthy:SHIZUKU",
        channelStates = mapOf(
            WorkMode.SHIZUKU to ChannelProbeState(WorkMode.SHIZUKU, ok, if (ok) "ok" else "unhealthy", 1_700_000_000_000L),
            WorkMode.ROOT to ChannelProbeState(WorkMode.ROOT, false, "unhealthy", 1_700_000_000_000L),
            WorkMode.ACCESSIBILITY to ChannelProbeState(WorkMode.ACCESSIBILITY, false, "unhealthy", 1_700_000_000_000L),
        ),
    )

    private fun normalPowerThermal() = DevicePowerThermalStatus(
        batteryPercent = 80,
        isCharging = false,
        temperatureC = 34.0,
        protectionEnabled = true,
        lowBatteryThresholdPercent = 15,
        overheatThresholdC = 45,
        autoPausedReason = null,
        lastUpdatedAtMs = 1_700_000_000_000L,
    )

    @Test
    fun keepAliveChecker_disconnectedShizuku_reportsWarningWithDirectConnectAction() {
        val report = KeepAliveHealthChecker.evaluate(
            baseSnapshot(ShizukuConnectionStatus.DISCONNECTED),
        )
        val item = report.items.first { it.id == "channel_shizuku" }
        assertEquals(HealthStatus.WARNING, item.status)
        assertEquals("立即连接", item.actionLabel)
        assertEquals(HealthFixAction.CONNECT_SHIZUKU, item.fixAction)
        assertTrue(item.subtitle.contains("已授权待命"))
        assertFalse(report.readyForBackgroundRun)
        assertTrue(report.scorePercent in 70..95)
    }

    @Test
    fun keepAliveChecker_connectingShizuku_reportsWarningWithoutAction() {
        val report = KeepAliveHealthChecker.evaluate(
            baseSnapshot(ShizukuConnectionStatus.CONNECTING),
        )
        val item = report.items.first { it.id == "channel_shizuku" }
        assertEquals(HealthStatus.WARNING, item.status)
        assertNull(item.actionLabel)
        assertNull(item.fixAction)
        assertTrue(item.subtitle.contains("正在拉起并连接"))
        assertFalse(report.readyForBackgroundRun)
    }

    @Test
    fun keepAliveChecker_missingShizukuStates_distinguishPermissionNotRunningAndNotInstalled() {
        val cases = listOf(
            Triple(ShizukuConnectionStatus.NEED_PERMISSION, "去授权", "尚未对本应用授权"),
            Triple(ShizukuConnectionStatus.NOT_RUNNING, "去启动", "尚未启动"),
            Triple(ShizukuConnectionStatus.NOT_INSTALLED, "去配置", "尚未安装"),
        )
        for ((status, expectedLabel, expectedSnippet) in cases) {
            val report = KeepAliveHealthChecker.evaluate(baseSnapshot(status))
            val item = report.items.first { it.id == "channel_shizuku" }
            assertEquals("status=$status", HealthStatus.MISSING, item.status)
            assertEquals("status=$status", expectedLabel, item.actionLabel)
            assertEquals("status=$status", HealthFixAction.OPEN_SHIZUKU_GUIDE, item.fixAction)
            assertTrue("status=$status subtitle=${item.subtitle}", item.subtitle.contains(expectedSnippet))
            assertFalse("status=$status", report.readyForBackgroundRun)
        }
    }

    @Test
    fun keepAliveChecker_xiaomiOemGuide_mentionsUsbDebuggingSecuritySettingsAndShizuku() {
        for (brand in listOf("Xiaomi", "Redmi", "POCO")) {
            val (title, body) = KeepAliveHealthChecker.resolveOemKeepAliveGuide(brand)
            assertTrue(title.contains("HyperOS"))
            assertTrue(body.contains("USB 调试（安全设置）"))
            assertTrue(body.contains("Shizuku"))
            assertTrue(body.contains("自启动"))
        }
    }

    @Test
    fun systemHealthEvaluator_shizukuBlockers_reflectExactConnectionState() {
        val cases = listOf(
            ShizukuConnectionStatus.DISCONNECTED to "status=DISCONNECTED",
            ShizukuConnectionStatus.CONNECTING to "status=CONNECTING",
            ShizukuConnectionStatus.NEED_PERMISSION to "status=NEED_PERMISSION",
            ShizukuConnectionStatus.NOT_RUNNING to "status=NOT_RUNNING",
            ShizukuConnectionStatus.NOT_INSTALLED to "status=NOT_INSTALLED",
        )
        for ((status, expectedToken) in cases) {
            val snapshot = SystemHealthEvaluator.evaluate(
                SystemHealthInput(
                    permissionSnapshot = baseSnapshot(status),
                    channelHealth = shizukuChannelSnapshot(ok = false),
                    accessibilityState = AccessibilityHealthState.NOT_ENABLED,
                    powerThermal = normalPowerThermal(),
                    collectedAtMs = 1_700_000_000_000L,
                ),
            )
            assertFalse("status=$status should block execution", snapshot.canExecuteScripts)
            assertTrue(
                "status=$status blockers=${snapshot.blockingIssues}",
                snapshot.blockingIssues.any { it.contains("Shizuku") && it.contains(expectedToken) },
            )
        }
    }
}
