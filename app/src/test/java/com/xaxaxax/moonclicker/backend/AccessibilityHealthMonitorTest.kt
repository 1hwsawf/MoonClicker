package com.xaxaxax.moonclicker.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityHealthMonitorTest {

    @Test
    fun `evaluateHealth returns CONNECTED when alive and not interrupted`() {
        assertEquals(
            AccessibilityHealthState.CONNECTED,
            AccessibilityHealthMonitor.evaluateHealth(
                isEnabledInSystemSettings = true,
                isServiceInstanceAlive = true,
                wasInterrupted = false,
                wasEverConnected = true,
            ),
        )
    }

    @Test
    fun `evaluateHealth returns INTERRUPTED when alive but interrupted`() {
        assertEquals(
            AccessibilityHealthState.INTERRUPTED,
            AccessibilityHealthMonitor.evaluateHealth(
                isEnabledInSystemSettings = true,
                isServiceInstanceAlive = true,
                wasInterrupted = true,
                wasEverConnected = true,
            ),
        )
    }

    @Test
    fun `evaluateHealth detects DISCONNECTED_ZOMBIE when enabled in settings but instance is dead`() {
        assertEquals(
            AccessibilityHealthState.DISCONNECTED_ZOMBIE,
            AccessibilityHealthMonitor.evaluateHealth(
                isEnabledInSystemSettings = true,
                isServiceInstanceAlive = false,
                wasInterrupted = false,
                wasEverConnected = false,
            ),
        )
    }

    @Test
    fun `evaluateHealth detects DISCONNECTED_ZOMBIE when previously connected then killed`() {
        assertEquals(
            AccessibilityHealthState.DISCONNECTED_ZOMBIE,
            AccessibilityHealthMonitor.evaluateHealth(
                isEnabledInSystemSettings = false,
                isServiceInstanceAlive = false,
                wasInterrupted = false,
                wasEverConnected = true,
            ),
        )
    }

    @Test
    fun `evaluateHealth returns NOT_ENABLED when never connected and not enabled`() {
        assertEquals(
            AccessibilityHealthState.NOT_ENABLED,
            AccessibilityHealthMonitor.evaluateHealth(
                isEnabledInSystemSettings = false,
                isServiceInstanceAlive = false,
                wasInterrupted = false,
                wasEverConnected = false,
            ),
        )
    }

    @Test
    fun `shouldShowRecoveryBanner only triggers in ACCESSIBILITY mode when not connected`() {
        assertTrue(
            AccessibilityHealthMonitor.shouldShowRecoveryBanner(
                WorkMode.ACCESSIBILITY,
                AccessibilityHealthState.DISCONNECTED_ZOMBIE,
            )
        )
        assertFalse(
            AccessibilityHealthMonitor.shouldShowRecoveryBanner(
                WorkMode.ACCESSIBILITY,
                AccessibilityHealthState.CONNECTED,
            )
        )
        assertFalse(
            AccessibilityHealthMonitor.shouldShowRecoveryBanner(
                WorkMode.SHIZUKU,
                AccessibilityHealthState.DISCONNECTED_ZOMBIE,
            )
        )
        assertFalse(
            AccessibilityHealthMonitor.shouldShowRecoveryBanner(
                WorkMode.ROOT,
                AccessibilityHealthState.NOT_ENABLED,
            )
        )
    }

    @Test
    fun `isComponentEnabledInSettingString matches both full and shorthand component names`() {
        val pkg = "com.xaxaxax.moonclicker"
        val cls = "com.xaxaxax.moonclicker.backend.MoonClickerAccessibilityService"
        assertTrue(
            AccessibilityHealthMonitor.isComponentEnabledInSettingString(
                "com.other.app/.Svc:$pkg/$cls",
                pkg,
                cls,
            )
        )
        assertTrue(
            AccessibilityHealthMonitor.isComponentEnabledInSettingString(
                "$pkg/.backend.MoonClickerAccessibilityService",
                pkg,
                cls,
            )
        )
        assertFalse(
            AccessibilityHealthMonitor.isComponentEnabledInSettingString(
                "com.other.app/.OtherAccessibilityService",
                pkg,
                cls,
            )
        )
    }
}
