package com.xaxaxax.moonclicker.permission

import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepAliveHealthCheckerTest {

    @Test
    fun evaluate_allGrantedInShizukuMode_returns100AndReady() {
        val report = KeepAliveHealthChecker.evaluate(
            HealthSnapshot(
                workMode = WorkMode.SHIZUKU,
                shizukuStatus = ShizukuConnectionStatus.CONNECTED,
                rootAvailable = false,
                accessibilityConnected = true,
                hasOverlayPermission = true,
                hasNotificationPermission = true,
                isIgnoringBatteryOptimizations = true,
                manufacturer = "Xiaomi",
            ),
        )
        assertEquals(100, report.scorePercent)
        assertTrue(report.readyForBackgroundRun)
        assertTrue(report.oemTitle.contains("小米"))
        assertTrue(report.items.all { it.status == HealthStatus.OK })
    }

    @Test
    fun evaluate_missingCoreChannelAndOverlay_marksNotReadyWithFixActions() {
        val report = KeepAliveHealthChecker.evaluate(
            HealthSnapshot(
                workMode = WorkMode.ROOT,
                shizukuStatus = ShizukuConnectionStatus.NOT_RUNNING,
                rootAvailable = false,
                accessibilityConnected = false,
                hasOverlayPermission = false,
                hasNotificationPermission = true,
                isIgnoringBatteryOptimizations = false,
                manufacturer = "HUAWEI",
            ),
        )
        assertFalse(report.readyForBackgroundRun)
        assertTrue(report.scorePercent < 50)
        val rootItem = report.items.first { it.id == "channel_root" }
        assertEquals(HealthStatus.MISSING, rootItem.status)
        assertEquals(HealthFixAction.REQUEST_ROOT, rootItem.fixAction)
        val batteryItem = report.items.first { it.id == "battery_whitelist" }
        assertEquals(HealthFixAction.REQUEST_BATTERY_WHITELIST, batteryItem.fixAction)
        assertTrue(report.oemTitle.contains("华为"))
    }

    @Test
    fun evaluate_accessibilityModeDoesNotDuplicateOptionalAccessibilityItem() {
        val report = KeepAliveHealthChecker.evaluate(
            HealthSnapshot(
                workMode = WorkMode.ACCESSIBILITY,
                shizukuStatus = ShizukuConnectionStatus.NOT_RUNNING,
                rootAvailable = false,
                accessibilityConnected = true,
                hasOverlayPermission = true,
                hasNotificationPermission = true,
                isIgnoringBatteryOptimizations = true,
                manufacturer = "Google",
            ),
        )
        assertEquals(100, report.scorePercent)
        assertTrue(report.readyForBackgroundRun)
        assertEquals(4, report.items.size)
        assertTrue(report.items.none { it.id == "aux_accessibility" })
        assertTrue(report.oemTitle.contains("通用"))
    }
}
