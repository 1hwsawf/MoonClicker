package com.xaxaxax.moonclicker.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveFrameRateControllerTest {

    @Test
    fun staysActiveOnChangingFrames() {
        val controller = AdaptiveFrameRateController(
            baseIntervalMs = 80L,
            idleIntervalMs = 320L,
            deepIdleIntervalMs = 600L,
            staticFramesBeforeIdle = 3,
            staticFramesBeforeDeepIdle = 6,
        )

        assertEquals(80L, controller.onFrameFingerprint(101L))
        assertEquals(FrameRateMode.ACTIVE, controller.currentMode())
        assertEquals(80L, controller.onFrameFingerprint(102L))
        assertEquals(80L, controller.onFrameFingerprint(103L))
        assertEquals(FrameRateMode.ACTIVE, controller.currentMode())

        val snap = controller.snapshot()
        assertEquals(3L, snap.totalFrames)
        assertEquals(0L, snap.throttledFrames)
        assertEquals(0, snap.consecutiveStaticFrames)
    }

    @Test
    fun stepsDownToIdleAndDeepIdleThenSnapsBackOnMotion() {
        val controller = AdaptiveFrameRateController(
            baseIntervalMs = 80L,
            idleIntervalMs = 320L,
            deepIdleIntervalMs = 600L,
            staticFramesBeforeIdle = 3,
            staticFramesBeforeDeepIdle = 6,
        )

        // 首帧建立指纹
        assertEquals(80L, controller.onFrameFingerprint(42L))
        // 连续 2 帧静止：尚未达阈值
        assertEquals(80L, controller.onFrameFingerprint(42L))
        assertEquals(80L, controller.onFrameFingerprint(42L))
        assertEquals(FrameRateMode.ACTIVE, controller.currentMode())

        // 第 3 帧静止：进入 IDLE
        assertEquals(320L, controller.onFrameFingerprint(42L))
        assertEquals(FrameRateMode.IDLE, controller.currentMode())

        // 第 4、5 帧静止：保持 IDLE
        assertEquals(320L, controller.onFrameFingerprint(42L))
        assertEquals(320L, controller.onFrameFingerprint(42L))
        assertEquals(FrameRateMode.IDLE, controller.currentMode())

        // 第 6 帧静止：进入 DEEP_IDLE
        assertEquals(600L, controller.onFrameFingerprint(42L))
        assertEquals(FrameRateMode.DEEP_IDLE, controller.currentMode())

        // 画面变化：零延迟瞬间恢复 ACTIVE
        assertEquals(80L, controller.onFrameFingerprint(99L))
        assertEquals(FrameRateMode.ACTIVE, controller.currentMode())

        val snap = controller.snapshot()
        assertEquals(8L, snap.totalFrames)
        assertEquals(4L, snap.throttledFrames)
        assertEquals(0, snap.consecutiveStaticFrames)
        assertEquals(99L, snap.lastFingerprint)
    }

    @Test
    fun manualIntervalOverridesAdaptiveAndRestoresCleanly() {
        val controller = AdaptiveFrameRateController(
            baseIntervalMs = 80L,
            idleIntervalMs = 320L,
            deepIdleIntervalMs = 600L,
            staticFramesBeforeIdle = 2,
            staticFramesBeforeDeepIdle = 4,
        )

        controller.setManualIntervalMs(150L)
        assertEquals(FrameRateMode.MANUAL, controller.currentMode())
        assertEquals(150L, controller.currentIntervalMs())

        repeat(5) {
            assertEquals(150L, controller.onFrameFingerprint(7L))
            assertEquals(FrameRateMode.MANUAL, controller.currentMode())
        }

        // 清除手动覆盖后根据累计静止帧立即恢复对应自适应档位
        controller.setManualIntervalMs(null)
        assertEquals(FrameRateMode.DEEP_IDLE, controller.currentMode())
        assertEquals(600L, controller.currentIntervalMs())
    }

    @Test
    fun disableAdaptiveResetsToBaseIntervalAndResetClearsStats() {
        val controller = AdaptiveFrameRateController(
            baseIntervalMs = 80L,
            idleIntervalMs = 320L,
            deepIdleIntervalMs = 600L,
            staticFramesBeforeIdle = 2,
            staticFramesBeforeDeepIdle = 4,
        )

        controller.onFrameFingerprint(1L)
        controller.onFrameFingerprint(1L)
        assertEquals(320L, controller.onFrameFingerprint(1L))
        assertEquals(FrameRateMode.IDLE, controller.currentMode())

        controller.setAdaptiveEnabled(false)
        assertFalse(controller.snapshot().adaptiveEnabled)
        assertEquals(FrameRateMode.ACTIVE, controller.currentMode())
        assertEquals(80L, controller.currentIntervalMs())
        assertEquals(80L, controller.onFrameFingerprint(1L))

        controller.setAdaptiveEnabled(true)
        assertTrue(controller.snapshot().adaptiveEnabled)
        controller.reset()
        val snap = controller.snapshot()
        assertEquals(0L, snap.totalFrames)
        assertEquals(0L, snap.throttledFrames)
        assertEquals(0, snap.consecutiveStaticFrames)
        assertEquals(FrameRateMode.ACTIVE, snap.mode)
    }

    @Test
    fun clampsInvalidConfigurationBoundsSafely() {
        val controller = AdaptiveFrameRateController(
            baseIntervalMs = -10L,
            idleIntervalMs = 5L,
            deepIdleIntervalMs = 999_999L,
            staticFramesBeforeIdle = 0,
            staticFramesBeforeDeepIdle = 0,
            minIntervalMs = 0L,
            maxIntervalMs = 0L,
        )

        assertEquals(1L, controller.onFrameFingerprint(1L))
        assertEquals(1L, controller.onFrameFingerprint(1L))
        controller.setManualIntervalMs(500L)
        assertEquals(1L, controller.currentIntervalMs())
    }
}
