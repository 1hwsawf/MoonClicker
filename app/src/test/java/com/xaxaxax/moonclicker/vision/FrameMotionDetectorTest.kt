package com.xaxaxax.moonclicker.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * M1-9 帧差分运动/静止检测（vision.diff_ratio / vision.wait_stable）端到端契约测试。
 */
class FrameMotionDetectorTest {

    private fun solidFrame(
        w: Int,
        h: Int,
        r: Int,
        g: Int,
        b: Int,
        frameId: Long = 1L,
    ): FrameBuffer {
        val pixels = ByteArray(w * h * 4)
        var i = 0
        while (i < pixels.size) {
            pixels[i] = r.toByte()
            pixels[i + 1] = g.toByte()
            pixels[i + 2] = b.toByte()
            pixels[i + 3] = 255.toByte()
            i += 4
        }
        return FrameBuffer(
            width = w,
            height = h,
            stride = w * 4,
            frameId = frameId,
            timestampMs = frameId * 100L,
            buffer = ByteBuffer.wrap(pixels),
            locked = false,
            reused = false,
        )
    }

    @Test
    fun computeDiffRatio_handlesIdenticalPartialChangeNegativeRoiAndResolutionMismatch() {
        val f1 = solidFrame(20, 20, 10, 20, 30, frameId = 1L)
        val f2 = solidFrame(20, 20, 10, 20, 30, frameId = 2L)

        // 1. 完全相同帧 -> diffRatio = 0.0
        val same = FrameMotionDetector.computeDiffRatio(f1, f2, step = 1)
        assertNotNull(same)
        assertEquals(0.0, same!!.diffRatio, 1e-6)
        assertEquals(0, same.changedPixels)
        assertEquals(400, same.sampledPixels)

        // 2. 仅修改上半区（y in 0..9）的像素 -> 整图 diffRatio = 0.5，下半区 ROI diffRatio = 0.0
        val buf2 = f2.buffer
        for (y in 0 until 10) {
            for (x in 0 until 20) {
                val off = (y * 20 + x) * 4
                buf2.put(off, 250.toByte())
            }
        }
        val half = FrameMotionDetector.computeDiffRatio(f1, f2, step = 1)
        assertNotNull(half)
        assertEquals(0.5, half!!.diffRatio, 1e-6)

        val bottomOnly = FrameMotionDetector.computeDiffRatio(f1, f2, roiX = 0, roiY = 10, roiW = 20, roiH = 10, step = 1)
        assertNotNull(bottomOnly)
        assertEquals(0.0, bottomOnly!!.diffRatio, 1e-6)

        // 3. 负 ROI 裁剪：roiY = -5, roiH = 10 -> 实际仅裁剪 [0, 5)，全变化 -> 1.0
        val negRoi = FrameMotionDetector.computeDiffRatio(f1, f2, roiX = 0, roiY = -5, roiW = 20, roiH = 10, step = 1)
        assertNotNull(negRoi)
        assertEquals(0, negRoi!!.roiY)
        assertEquals(5, negRoi.roiH)
        assertEquals(1.0, negRoi.diffRatio, 1e-6)

        // 4. 分辨率变化 -> 明确判定 diffRatio = 1.0
        val resized = solidFrame(40, 20, 10, 20, 30, frameId = 3L)
        val mismatch = FrameMotionDetector.computeDiffRatio(f1, resized, step = 1)
        assertNotNull(mismatch)
        assertEquals(1.0, mismatch!!.diffRatio, 1e-6)

        // 5. 完全越界 ROI -> null
        assertNull(FrameMotionDetector.computeDiffRatio(f1, f2, roiX = 100, roiY = 100, roiW = 10, roiH = 10))
    }

    @Test
    fun waitStable_worksWithInPlaceSingleFrameCacheAndDetectsStabilityAfterAnimation() {
        val clock = AtomicLong(1000L)
        val seq = AtomicInteger(0)
        // 前 3 帧模拟弹窗动画（像素色值不断变化），第 4 帧起完全静止
        val cache = SingleFrameCache {
            val n = seq.incrementAndGet()
            val v = if (n <= 3) (n * 60) else 200
            val w = 24
            val h = 24
            val pixels = ByteArray(w * h * 4)
            var i = 0
            while (i < pixels.size) {
                pixels[i] = v.toByte()
                pixels[i + 1] = v.toByte()
                pixels[i + 2] = v.toByte()
                pixels[i + 3] = 255.toByte()
                i += 4
            }
            RawRgbaFrame(width = w, height = h, stride = w * 4, timestampMs = clock.get(), pixels = pixels)
        }

        val result = cache.waitStable(
            stableMs = 200L,
            timeoutMs = 2_000L,
            pollIntervalMs = 50L,
            maxDiffRatio = 0.01,
            step = 2,
            clockMs = { clock.get() },
            sleepMs = { dt -> clock.addAndGet(dt) },
        )

        assertTrue("Expected stable after animation settles: $result", result.stable)
        assertFalse(result.timedOut)
        assertFalse(result.cancelled)
        assertTrue(result.stableDurationMs >= 200L)
        assertEquals(0.0, result.lastDiffRatio, 1e-6)
        assertTrue(result.samples >= 6)
    }

    @Test
    fun waitStable_timesOutWhenScreenKeepsChanging() {
        val clock = AtomicLong(0L)
        val seq = AtomicInteger(0)
        val cache = SingleFrameCache {
            val n = seq.incrementAndGet()
            val v = (n * 53) and 0xFF
            val w = 16
            val h = 16
            val pixels = ByteArray(w * h * 4) { v.toByte() }
            RawRgbaFrame(width = w, height = h, stride = w * 4, timestampMs = clock.get(), pixels = pixels)
        }

        val result = cache.waitStable(
            stableMs = 200L,
            timeoutMs = 400L,
            pollIntervalMs = 50L,
            maxDiffRatio = Double.NaN, // 校验非有限阈值安全回退默认 0.01
            clockMs = { clock.get() },
            sleepMs = { dt -> clock.addAndGet(dt) },
        )

        assertFalse(result.stable)
        assertTrue(result.timedOut)
        assertFalse(result.cancelled)
        assertTrue(result.elapsedMs >= 400L)
    }

    @Test
    fun waitStable_honorsCancellationTokenSymmetrically() {
        val clock = AtomicLong(0L)
        val cancelled = AtomicBoolean(false)
        val seq = AtomicInteger(0)
        val cache = SingleFrameCache {
            val n = seq.incrementAndGet()
            if (n >= 2) cancelled.set(true)
            val w = 16
            val h = 16
            val pixels = ByteArray(w * h * 4) { (n * 40).toByte() }
            RawRgbaFrame(width = w, height = h, stride = w * 4, timestampMs = clock.get(), pixels = pixels)
        }

        val result = cache.waitStable(
            stableMs = 500L,
            timeoutMs = 5_000L,
            pollIntervalMs = 50L,
            isCancelled = { cancelled.get() },
            clockMs = { clock.get() },
            sleepMs = { dt -> clock.addAndGet(dt) },
        )

        assertFalse(result.stable)
        assertFalse(result.timedOut)
        assertTrue(result.cancelled)
        assertTrue("Cancellation must stop well before timeout", result.elapsedMs < 500L)
    }
}
