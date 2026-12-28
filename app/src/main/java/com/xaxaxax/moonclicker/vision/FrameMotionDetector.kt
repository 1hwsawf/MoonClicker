package com.xaxaxax.moonclicker.vision

import kotlin.math.abs

/**
 * 单次帧差分检测结果（M1-9）。
 */
data class FrameDiffResult(
    /** 变化像素占采样总像素的比例，范围 `[0.0, 1.0]`。 */
    val diffRatio: Double,
    /** 超过色差阈值的变化像素数。 */
    val changedPixels: Int,
    /** 参与采样的总像素数。 */
    val sampledPixels: Int,
    val roiX: Int,
    val roiY: Int,
    val roiW: Int,
    val roiH: Int,
)

/**
 * `vision.wait_stable` 静止等待结果（M1-9），具备超时与取消对称语义。
 */
data class WaitStableResult(
    /** 是否在超时前达到持续静止阈值。 */
    val stable: Boolean,
    /** 整体等待耗时（单调时钟毫秒）。 */
    val elapsedMs: Long,
    /** 达成或退出时的连续静止时长（毫秒）。 */
    val stableDurationMs: Long,
    /** 最近一次帧差分比例 `[0.0, 1.0]`。 */
    val lastDiffRatio: Double,
    /** 实际采样帧次数。 */
    val samples: Int,
    /** 是否因超时退出。 */
    val timedOut: Boolean,
    /** 是否因外部取消退出。 */
    val cancelled: Boolean,
)

/**
 * 帧差分运动/静止检测器（M1-9：`vision.diff_ratio` / `vision.wait_stable`）：
 * - 直接基于 `FrameBuffer` 按 `y * stride + x * 4` 采样对比，零整图拷贝；
 * - 支持与 `SingleFrameCache` 单帧原地复用缓冲无缝协作（仅快照裁剪后 ROI 字节，上限 `16MB`）；
 * - 默认采用单调时钟 `System.nanoTime()` 免疫系统壁钟回拨，支持超时与取消令牌即时中断。
 */
object FrameMotionDetector {
    /** 连续帧对比时允许快照的单个 ROI 最大字节数（16MB）。 */
    const val MAX_ROI_SNAPSHOT_BYTES: Long = 16L * 1024L * 1024L
    const val DEFAULT_PIXEL_THRESHOLD: Int = 12
    const val DEFAULT_STEP: Int = 2
    const val DEFAULT_MAX_DIFF_RATIO: Double = 0.01
    const val DEFAULT_STABLE_MS: Long = 300L
    const val DEFAULT_TIMEOUT_MS: Long = 5_000L
    const val DEFAULT_POLL_INTERVAL_MS: Long = 80L
    const val MIN_TIMEOUT_MS: Long = 50L
    const val MAX_TIMEOUT_MS: Long = 300_000L
    const val MIN_POLL_INTERVAL_MS: Long = 10L
    const val MAX_POLL_INTERVAL_MS: Long = 5_000L

    data class RoiSnapshot(
        val srcWidth: Int,
        val srcHeight: Int,
        val roiX: Int,
        val roiY: Int,
        val roiW: Int,
        val roiH: Int,
        val compactRgba: ByteArray,
    )

    /**
     * 计算两帧在指定 ROI 内的像素变化比例 `[0.0, 1.0]`。
     * 若两帧分辨率不同，直接判定为 `diffRatio = 1.0`；若帧无效或裁剪后 ROI 为空返回 `null`。
     */
    fun computeDiffRatio(
        prev: FrameBuffer,
        curr: FrameBuffer,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = Int.MAX_VALUE,
        roiH: Int = Int.MAX_VALUE,
        pixelThreshold: Int = DEFAULT_PIXEL_THRESHOLD,
        step: Int = DEFAULT_STEP,
    ): FrameDiffResult? {
        if (!prev.isValid || !curr.isValid || roiW <= 0 || roiH <= 0) return null
        val x0 = roiX.coerceIn(0, curr.width)
        val y0 = roiY.coerceIn(0, curr.height)
        val x1 = (roiX.toLong() + roiW.toLong()).coerceIn(0L, curr.width.toLong()).toInt()
        val y1 = (roiY.toLong() + roiH.toLong()).coerceIn(0L, curr.height.toLong()).toInt()
        val cw = x1 - x0
        val ch = y1 - y0
        if (cw <= 0 || ch <= 0) return null

        if (prev.width != curr.width || prev.height != curr.height) {
            return FrameDiffResult(
                diffRatio = 1.0,
                changedPixels = 1,
                sampledPixels = 1,
                roiX = x0,
                roiY = y0,
                roiW = cw,
                roiH = ch,
            )
        }

        val tol = pixelThreshold.coerceIn(0, 255)
        val safeStep = step.coerceAtLeast(1)
        val pBuf = prev.buffer
        val cBuf = curr.buffer
        var sampled = 0
        var changed = 0
        var y = y0
        while (y < y1) {
            val pRow = y * prev.stride
            val cRow = y * curr.stride
            var x = x0
            while (x < x1) {
                val pOff = pRow + x * 4
                val cOff = cRow + x * 4
                val dr = abs((pBuf.get(pOff).toInt() and 0xFF) - (cBuf.get(cOff).toInt() and 0xFF))
                val dg = abs((pBuf.get(pOff + 1).toInt() and 0xFF) - (cBuf.get(cOff + 1).toInt() and 0xFF))
                val db = abs((pBuf.get(pOff + 2).toInt() and 0xFF) - (cBuf.get(cOff + 2).toInt() and 0xFF))
                if (dr > tol || dg > tol || db > tol) {
                    changed++
                }
                sampled++
                x += safeStep
            }
            y += safeStep
        }
        if (sampled == 0) return null
        return FrameDiffResult(
            diffRatio = changed.toDouble() / sampled.toDouble(),
            changedPixels = changed,
            sampledPixels = sampled,
            roiX = x0,
            roiY = y0,
            roiW = cw,
            roiH = ch,
        )
    }

    /**
     * 轮询等待画面（或指定 ROI）连续静止达到 [stableMs]，用于等待弹窗/动画完全稳定后再找图或 OCR。
     * - 仅拷贝 ROI 紧缩像素用于与上一帧比对，兼容 `SingleFrameCache` 原地覆写单帧内存；
     * - 响应 [isCancelled] 立即中断，严格受 [timeoutMs] 约束。
     */
    fun waitStable(
        sampleRoi: (roiX: Int, roiY: Int, roiW: Int, roiH: Int) -> RoiSnapshot?,
        stableMs: Long = DEFAULT_STABLE_MS,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        maxDiffRatio: Double = DEFAULT_MAX_DIFF_RATIO,
        pixelThreshold: Int = DEFAULT_PIXEL_THRESHOLD,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = Int.MAX_VALUE,
        roiH: Int = Int.MAX_VALUE,
        step: Int = DEFAULT_STEP,
        isCancelled: () -> Boolean = { false },
        clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
        sleepMs: (Long) -> Unit = { Thread.sleep(it) },
    ): WaitStableResult {
        val safeTimeout = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        val safeStable = stableMs.coerceIn(0L, safeTimeout)
        val safePoll = pollIntervalMs.coerceIn(MIN_POLL_INTERVAL_MS, MAX_POLL_INTERVAL_MS)
        val safeMaxDiff = if (maxDiffRatio.isFinite()) maxDiffRatio.coerceIn(0.0, 1.0) else DEFAULT_MAX_DIFF_RATIO
        val safeTol = pixelThreshold.coerceIn(0, 255)
        val safeStep = step.coerceAtLeast(1)

        val startMs = clockMs()
        if (isCancelled()) {
            return WaitStableResult(
                stable = false,
                elapsedMs = 0L,
                stableDurationMs = 0L,
                lastDiffRatio = 1.0,
                samples = 0,
                timedOut = false,
                cancelled = true,
            )
        }

        var prev: RoiSnapshot? = null
        var stableSinceMs: Long? = null
        var lastDiff = 1.0
        var samples = 0

        while (true) {
            if (isCancelled()) {
                val now = clockMs()
                val stableDur = stableSinceMs?.let { (now - it).coerceAtLeast(0L) } ?: 0L
                return WaitStableResult(
                    stable = false,
                    elapsedMs = (now - startMs).coerceAtLeast(0L),
                    stableDurationMs = stableDur,
                    lastDiffRatio = lastDiff,
                    samples = samples,
                    timedOut = false,
                    cancelled = true,
                )
            }

            val curr = sampleRoi(roiX, roiY, roiW, roiH)
            val now = clockMs()
            val elapsed = (now - startMs).coerceAtLeast(0L)

            if (curr != null) {
                samples++
                val baseline = prev
                if (baseline != null) {
                    val diff = computeSnapshotDiffRatio(baseline, curr, safeTol, safeStep)
                    lastDiff = diff
                    if (diff <= safeMaxDiff) {
                        if (stableSinceMs == null) {
                            stableSinceMs = now
                        }
                        val stableDur = (now - stableSinceMs).coerceAtLeast(0L)
                        if (stableDur >= safeStable) {
                            return WaitStableResult(
                                stable = true,
                                elapsedMs = elapsed,
                                stableDurationMs = stableDur,
                                lastDiffRatio = lastDiff,
                                samples = samples,
                                timedOut = false,
                                cancelled = false,
                            )
                        }
                    } else {
                        stableSinceMs = null
                    }
                } else if (safeStable == 0L) {
                    return WaitStableResult(
                        stable = true,
                        elapsedMs = elapsed,
                        stableDurationMs = 0L,
                        lastDiffRatio = 0.0,
                        samples = samples,
                        timedOut = false,
                        cancelled = false,
                    )
                }
                prev = curr
            } else {
                stableSinceMs = null
            }

            val remaining = safeTimeout - elapsed
            if (remaining <= 0L) {
                val stableDur = stableSinceMs?.let { (now - it).coerceAtLeast(0L) } ?: 0L
                return WaitStableResult(
                    stable = false,
                    elapsedMs = elapsed,
                    stableDurationMs = stableDur,
                    lastDiffRatio = lastDiff,
                    samples = samples,
                    timedOut = true,
                    cancelled = false,
                )
            }

            val toSleep = minOf(safePoll, remaining)
            try {
                sleepMs(toSleep)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                val after = clockMs()
                return WaitStableResult(
                    stable = false,
                    elapsedMs = (after - startMs).coerceAtLeast(0L),
                    stableDurationMs = stableSinceMs?.let { (after - it).coerceAtLeast(0L) } ?: 0L,
                    lastDiffRatio = lastDiff,
                    samples = samples,
                    timedOut = false,
                    cancelled = true,
                )
            }
        }
    }

    fun captureRoiSnapshot(
        frame: FrameBuffer,
        roiX: Int,
        roiY: Int,
        roiW: Int,
        roiH: Int,
    ): RoiSnapshot? {
        if (!frame.isValid || roiW <= 0 || roiH <= 0) return null
        val x0 = roiX.coerceIn(0, frame.width)
        val y0 = roiY.coerceIn(0, frame.height)
        val x1 = (roiX.toLong() + roiW.toLong()).coerceIn(0L, frame.width.toLong()).toInt()
        val y1 = (roiY.toLong() + roiH.toLong()).coerceIn(0L, frame.height.toLong()).toInt()
        val cw = x1 - x0
        val ch = y1 - y0
        if (cw <= 0 || ch <= 0) return null
        val bytesLong = cw.toLong() * ch.toLong() * 4L
        if (bytesLong <= 0L || bytesLong > MAX_ROI_SNAPSHOT_BYTES) return null

        val compact = ByteArray(bytesLong.toInt())
        val buf = frame.buffer
        val rowBytes = cw * 4
        for (row in 0 until ch) {
            val srcOff = (y0 + row) * frame.stride + x0 * 4
            val dstOff = row * rowBytes
            for (i in 0 until rowBytes) {
                compact[dstOff + i] = buf.get(srcOff + i)
            }
        }
        return RoiSnapshot(
            srcWidth = frame.width,
            srcHeight = frame.height,
            roiX = x0,
            roiY = y0,
            roiW = cw,
            roiH = ch,
            compactRgba = compact,
        )
    }

    private fun computeSnapshotDiffRatio(
        prev: RoiSnapshot,
        curr: RoiSnapshot,
        tol: Int,
        step: Int,
    ): Double {
        if (prev.srcWidth != curr.srcWidth || prev.srcHeight != curr.srcHeight ||
            prev.roiW != curr.roiW || prev.roiH != curr.roiH ||
            prev.compactRgba.size != curr.compactRgba.size
        ) {
            return 1.0
        }
        val w = curr.roiW
        val h = curr.roiH
        val p = prev.compactRgba
        val c = curr.compactRgba
        var sampled = 0
        var changed = 0
        var y = 0
        while (y < h) {
            val rowOff = y * w * 4
            var x = 0
            while (x < w) {
                val off = rowOff + x * 4
                val dr = abs((p[off].toInt() and 0xFF) - (c[off].toInt() and 0xFF))
                val dg = abs((p[off + 1].toInt() and 0xFF) - (c[off + 1].toInt() and 0xFF))
                val db = abs((p[off + 2].toInt() and 0xFF) - (c[off + 2].toInt() and 0xFF))
                if (dr > tol || dg > tol || db > tol) {
                    changed++
                }
                sampled++
                x += step
            }
            y += step
        }
        return if (sampled == 0) 1.0 else changed.toDouble() / sampled.toDouble()
    }
}
