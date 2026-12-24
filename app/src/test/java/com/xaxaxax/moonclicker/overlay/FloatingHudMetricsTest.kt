package com.xaxaxax.moonclicker.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingHudMetricsTest {

    @Test
    fun `frame sliding window computes fps and latency accurately`() {
        val metrics = FloatingHudMetrics()
        // 5 frames spaced 250ms apart => 4 intervals over 1000ms => 4.0 fps
        metrics.recordFrameCapture(captureLatencyMs = 28L, nowMs = 1_000L)
        metrics.recordFrameCapture(captureLatencyMs = 31L, nowMs = 1_250L)
        metrics.recordFrameCapture(captureLatencyMs = 29L, nowMs = 1_500L)
        metrics.recordFrameCapture(captureLatencyMs = 35L, nowMs = 1_750L)
        metrics.recordFrameCapture(captureLatencyMs = 32L, nowMs = 2_000L)

        val snap = metrics.snapshot(nowMs = 2_000L)
        assertEquals(4.0, snap.fps, 0.05)
        assertEquals(32L, snap.lastFrameLatencyMs)

        // After 6s idle, old timestamps expire and FPS drops back to 0
        val expired = metrics.snapshot(nowMs = 8_500L)
        assertEquals(0.0, expired.fps, 0.001)
    }

    @Test
    fun `vision op recording and log line parser track last and average ms`() {
        val metrics = FloatingHudMetrics()
        assertTrue(metrics.ingestLogLine("[INFO] vision.find_image matched btn_ok in 20ms"))
        assertTrue(metrics.ingestLogLine("OCR 识别完成 耗时: 40ms"))
        assertFalse(metrics.ingestLogLine("normal heartbeat log without timing"))

        val snap = metrics.snapshot(nowMs = 1_000L)
        assertEquals(2, snap.visionOpCount)
        assertEquals("OCR", snap.lastVisionOpName)
        assertEquals(40L, snap.lastVisionOpMs)
        assertEquals(30L, snap.avgVisionOpMs)
        assertTrue(snap.formatExpandedHudLine().contains("OCR 40ms(均30ms)"))
    }

    @Test
    fun `script elapsed timer freezes on pause and resumes without counting paused gap`() {
        val metrics = FloatingHudMetrics()
        metrics.onScriptRunStateChanged(running = true, paused = false, runningScriptName = "DailyTask", nowMs = 10_000L)
        assertEquals(5_000L, metrics.snapshot(nowMs = 15_000L).elapsedMs)

        // Pause at t=15s
        metrics.onScriptRunStateChanged(running = true, paused = true, runningScriptName = "DailyTask", nowMs = 15_000L)
        assertEquals(5_000L, metrics.snapshot(nowMs = 25_000L).elapsedMs)
        assertTrue(metrics.snapshot(nowMs = 25_000L).formatCompactCapsuleText().contains("⏸00:05"))

        // Resume at t=25s, check at t=30s => total 10s
        metrics.onScriptRunStateChanged(running = true, paused = false, runningScriptName = "DailyTask", nowMs = 25_000L)
        assertEquals(10_000L, metrics.snapshot(nowMs = 30_000L).elapsedMs)
        assertTrue(metrics.snapshot(nowMs = 30_000L).formatExpandedHudLine().contains("运行 00:10"))

        // Stop resets cleanly
        metrics.onScriptRunStateChanged(running = false, paused = false, nowMs = 31_000L)
        val stopped = metrics.snapshot(nowMs = 32_000L)
        assertFalse(stopped.isScriptRunning)
        assertEquals(0L, stopped.elapsedMs)
        assertTrue(stopped.formatExpandedHudLine().contains("待机"))
    }

    @Test
    fun `resetMetrics symmetrically clears all counters and timers`() {
        val metrics = FloatingHudMetrics()
        metrics.recordFrameCapture(25L, nowMs = 1_000L)
        metrics.recordFrameCapture(25L, nowMs = 1_500L)
        metrics.recordVisionOp("找图", 18L)
        metrics.onScriptRunStateChanged(running = true, paused = false, runningScriptName = "Demo", nowMs = 1_000L)

        metrics.resetMetrics()
        val snap = metrics.snapshot(nowMs = 2_000L)
        assertEquals(0.0, snap.fps, 0.001)
        assertEquals(0L, snap.lastFrameLatencyMs)
        assertEquals(0L, snap.lastVisionOpMs)
        assertEquals(0, snap.visionOpCount)
        assertFalse(snap.isScriptRunning)
        assertEquals("HUD", snap.formatCompactCapsuleText())
    }

    @Test
    fun `formatElapsed handles minutes and hours`() {
        assertEquals("00:00", FloatingHudMetrics.formatElapsed(0L))
        assertEquals("01:05", FloatingHudMetrics.formatElapsed(65_000L))
        assertEquals("1:01:01", FloatingHudMetrics.formatElapsed(3_661_000L))
    }
}
