package com.xaxaxax.moonclicker.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeKeyEmergencyStopperTest {

    @Test
    fun stopMode_triggersOnceWithinDebounceWindowAndIgnoresWhenIdle() {
        var now = 1_000L
        val stopper = VolumeKeyEmergencyStopper(debounceMs = 600L) { now }

        // 无脚本运行时忽略
        assertEquals(
            VolumeKeyTriggerResult.IGNORED,
            stopper.onVolumeDownTriggered(VolumeKeyShortcutAction.STOP, isAnyScriptRunning = false, isAnyScriptPaused = false),
        )

        // 运行中首次触发急停
        assertEquals(
            VolumeKeyTriggerResult.STOPPED,
            stopper.onVolumeDownTriggered(VolumeKeyShortcutAction.STOP, isAnyScriptRunning = true, isAnyScriptPaused = false),
        )

        // 600ms 防抖窗口内双通道重复到达被忽略
        now += 200L
        assertEquals(
            VolumeKeyTriggerResult.IGNORED,
            stopper.onVolumeDownTriggered(VolumeKeyShortcutAction.STOP, isAnyScriptRunning = true, isAnyScriptPaused = false),
        )

        // 超过防抖窗口后允许再次触发
        now += 500L
        assertEquals(
            VolumeKeyTriggerResult.STOPPED,
            stopper.onVolumeDownTriggered(VolumeKeyShortcutAction.STOP, isAnyScriptRunning = true, isAnyScriptPaused = false),
        )
    }

    @Test
    fun pauseResumeMode_togglesBetweenPausedAndResumedAndRespectsOffMode() {
        var now = 10_000L
        val stopper = VolumeKeyEmergencyStopper(debounceMs = 500L) { now }

        assertEquals(
            VolumeKeyTriggerResult.PAUSED,
            stopper.onVolumeDownTriggered(VolumeKeyShortcutAction.PAUSE_RESUME, isAnyScriptRunning = true, isAnyScriptPaused = false),
        )

        now += 600L
        assertEquals(
            VolumeKeyTriggerResult.RESUMED,
            stopper.onVolumeDownTriggered(VolumeKeyShortcutAction.PAUSE_RESUME, isAnyScriptRunning = true, isAnyScriptPaused = true),
        )

        now += 600L
        assertEquals(
            VolumeKeyTriggerResult.IGNORED,
            stopper.onVolumeDownTriggered(VolumeKeyShortcutAction.OFF, isAnyScriptRunning = true, isAnyScriptPaused = false),
        )
    }

    @Test
    fun volumeDecreaseDetection_validatesStreamValues() {
        assertTrue(VolumeKeyEmergencyStopper.isVolumeDecreased(prevValue = 10, newValue = 9))
        assertFalse(VolumeKeyEmergencyStopper.isVolumeDecreased(prevValue = 10, newValue = 10))
        assertFalse(VolumeKeyEmergencyStopper.isVolumeDecreased(prevValue = 10, newValue = 11))
        assertFalse(VolumeKeyEmergencyStopper.isVolumeDecreased(prevValue = -1, newValue = 5))
    }
}
