package com.xaxaxax.moonclicker.engine

import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.service.ActivityLaunchValidator
import com.xaxaxax.moonclicker.service.LauncherAppFormatter
import com.xaxaxax.moonclicker.service.PermissionGrantValidator
import com.xaxaxax.moonclicker.service.TaskQueryNormalizer
import com.xaxaxax.moonclicker.shizuku.UserServiceAutoStopper
import com.xaxaxax.moonclicker.shizuku.UserServiceLeases
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class EngineServiceAppTaskAndLeaseHardeningTest {

    @Test
    fun `LauncherAppFormatter strips pipe newlines control chars and caps length`() {
        val entry = LauncherAppFormatter.formatEntry(
            packageName = "com.example.game",
            rawLabel = "Hero|RPG\nLine2\r\t\u0007End",
        )
        assertEquals("com.example.game|Hero RPG Line2  End", entry)

        // Blank label falls back to package name
        assertEquals(
            "com.example.game|com.example.game",
            LauncherAppFormatter.formatEntry("com.example.game", "  |\n\r  "),
        )

        // Overlong label is bounded to MAX_LABEL_LENGTH
        val longLabel = "A".repeat(LauncherAppFormatter.MAX_LABEL_LENGTH + 50)
        val sanitized = LauncherAppFormatter.sanitizeLabel(longLabel)
        assertEquals(LauncherAppFormatter.MAX_LABEL_LENGTH, sanitized.length)

        // Invalid package names are rejected
        assertNull(LauncherAppFormatter.formatEntry(null, "App"))
        assertNull(LauncherAppFormatter.formatEntry("   ", "App"))
        assertNull(LauncherAppFormatter.formatEntry("com.evil|pkg", "App"))
        assertNull(LauncherAppFormatter.formatEntry("com.evil\npkg", "App"))
    }

    @Test
    fun `ActivityLaunchValidator and PermissionGrantValidator enforce strict naming and result codes`() {
        assertTrue(ActivityLaunchValidator.isValidPackageName("com.xaxaxax.moonclicker"))
        assertTrue(ActivityLaunchValidator.isValidPackageName("a.b_1.c2"))
        assertFalse(ActivityLaunchValidator.isValidPackageName(""))
        assertFalse(ActivityLaunchValidator.isValidPackageName("singleword"))
        assertFalse(ActivityLaunchValidator.isValidPackageName("com.bad pkg"))
        assertFalse(ActivityLaunchValidator.isValidPackageName("com.bad\npkg"))
        assertFalse(ActivityLaunchValidator.isValidPackageName("1com.starts.digit"))
        assertFalse(ActivityLaunchValidator.isValidPackageName("com." + "a".repeat(260)))

        assertTrue(ActivityLaunchValidator.isStartResultSuccess(0))
        assertTrue(ActivityLaunchValidator.isStartResultSuccess(2))
        assertFalse(ActivityLaunchValidator.isStartResultSuccess(-1))
        assertFalse(ActivityLaunchValidator.isStartResultSuccess(-91))
        assertFalse(ActivityLaunchValidator.isStartResultSuccess(-96))

        assertTrue(PermissionGrantValidator.isValidPackageName("com.example.app"))
        assertFalse(PermissionGrantValidator.isValidPackageName("com.example/app"))
        assertTrue(PermissionGrantValidator.isValidPermissionName("android.permission.SYSTEM_ALERT_WINDOW"))
        assertFalse(PermissionGrantValidator.isValidPermissionName(""))
        assertFalse(PermissionGrantValidator.isValidPermissionName("SYSTEM_ALERT_WINDOW"))
        assertFalse(PermissionGrantValidator.isValidPermissionName("android.permission.BAD;rm"))
    }

    @Test
    fun `TaskQueryNormalizer filters invalid entries deduplicates in order and caps size`() {
        val raw = listOf(
            "com.example.a" to 0,
            null to 0,
            "   " to 1,
            "com.example.ctrl\n" to 0,
            "com.example.neg" to -1,
            "com.example.a" to 0, // duplicate
            "com.example.b" to 2,
            "com.example.a" to 2, // same pkg on different display is distinct
            "com.example.c" to 3,
        )

        val normalized = TaskQueryNormalizer.normalizePairs(raw, maxItems = 3)
        assertEquals(
            listOf(
                "com.example.a" to 0,
                "com.example.b" to 2,
                "com.example.a" to 2,
            ),
            normalized,
        )

        // Non-positive maxItems is clamped to at least 1
        assertEquals(
            listOf("com.example.a" to 0),
            TaskQueryNormalizer.normalizePairs(raw, maxItems = 0),
        )
    }

    @Test
    fun `UserServiceLeases tryRelease and acquireHandle are safe and idempotent`() {
        val leases = UserServiceLeases()
        assertFalse(leases.tryRelease())
        assertEquals(0, leases.count.value)

        val handle = leases.acquireHandle()
        assertEquals(1, leases.count.value)

        handle.close()
        assertEquals(0, leases.count.value)
        // Double close is a no-op and does not throw
        handle.close()
        assertEquals(0, leases.count.value)

        leases.acquire()
        assertTrue(leases.tryRelease())
        assertEquals(0, leases.count.value)
        assertFalse(leases.tryRelease())
    }

    @Test
    fun `UserServiceAutoStopper supports symmetric close clamps negative grace and isolates stop exceptions`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val leases = UserServiceLeases()
            val service = MutableStateFlow<IMoonClickerService?>(mockk())
            var stopCalls = 0

            // 1. close() cancels pending idle stop before grace elapses
            val stopperToClose = UserServiceAutoStopper(
                leases = leases,
                serviceFlow = service,
                hasActiveDisplays = { false },
                stop = { stopCalls++ },
                grace = 10.seconds,
                dispatcher = dispatcher,
            )
            runCurrent()
            advanceTimeBy(5.seconds)
            stopperToClose.close()
            advanceUntilIdle()
            assertEquals(0, stopCalls)

            // 2. Negative grace clamps to zero and throwing stop() does not kill observer coroutine
            var failFirst = true
            val resilientStopper = UserServiceAutoStopper(
                leases = leases,
                serviceFlow = service,
                hasActiveDisplays = { false },
                stop = {
                    stopCalls++
                    if (failFirst) {
                        failFirst = false
                        throw IllegalStateException("transient stop failure")
                    }
                },
                grace = (-5).seconds,
                dispatcher = dispatcher,
            )
            try {
                runCurrent()
                advanceUntilIdle()
                assertEquals(1, stopCalls)

                // Acquire and release lease again to trigger a second idle cycle
                leases.acquire()
                runCurrent()
                leases.release()
                runCurrent()
                advanceUntilIdle()
                assertEquals(2, stopCalls)
            } finally {
                resilientStopper.close()
            }
        }
}
