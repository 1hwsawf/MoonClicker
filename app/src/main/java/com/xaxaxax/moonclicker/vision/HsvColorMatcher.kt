package com.xaxaxax.moonclicker.vision

import kotlin.math.abs

/**
 * HSV 色彩值：`h` ∈ `[0, 360)`，`s` ∈ `[0, 1]`，`v` ∈ `[0, 1]`。
 */
data class HsvColor(
    val h: Float,
    val s: Float,
    val v: Float,
)

/**
 * HSV 范围匹配条件，支持色相环绕（例如红色区间 `hMin = 350f, hMax = 10f` 匹配 `[350, 360) ∪ [0, 10]`）。
 */
data class HsvRange(
    val hMin: Float,
    val hMax: Float,
    val sMin: Float = 0f,
    val sMax: Float = 1f,
    val vMin: Float = 0f,
    val vMax: Float = 1f,
) {
    fun sanitized(): HsvRange {
        fun normHue(v: Float, fallback: Float): Float {
            if (!v.isFinite()) return fallback
            val mod = v % 360f
            return if (mod < 0f) mod + 360f else mod
        }
        val shMin = normHue(hMin, 0f)
        val shMax = normHue(hMax, 360f)
        val ssMin = if (sMin.isFinite()) sMin.coerceIn(0f, 1f) else 0f
        val ssMax = if (sMax.isFinite()) sMax.coerceIn(ssMin, 1f) else 1f
        val svMin = if (vMin.isFinite()) vMin.coerceIn(0f, 1f) else 0f
        val svMax = if (vMax.isFinite()) vMax.coerceIn(svMin, 1f) else 1f
        return HsvRange(shMin, shMax, ssMin, ssMax, svMin, svMax)
    }

    fun matches(h: Float, s: Float, v: Float): Boolean {
        if (s < sMin || s > sMax || v < vMin || v > vMax) return false
        return if (hMin <= hMax) {
            h in hMin..hMax
        } else {
            // 色相环绕（如 350°..10° 跨 0° 红色区）
            h >= hMin || h <= hMax
        }
    }
}

/**
 * 区域颜色占比统计结果（M1-7：`vision.color_ratio`）。
 */
data class ColorRatioResult(
    /** 命中像素占区域采样总像素的比例 `[0.0, 1.0]`。 */
    val ratio: Double,
    val matchedPixels: Int,
    val sampledPixels: Int,
    val roiX: Int,
    val roiY: Int,
    val roiW: Int,
    val roiH: Int,
)

/**
 * HSV 色彩空间找色与区域颜色占比统计引擎（M1-7）：
 * - 直接按 `y * stride + x * 4` 偏移读取 `FrameBuffer` 像素，不拷贝整图；
 * - 支持色相环绕区间应对游戏光照/阴影变化，支持血条/冷却/状态栏占比统计。
 */
object HsvColorMatcher {

    /** 标准 RGB (`0..255`) 转 HSV (`h: 0..360, s: 0..1, v: 0..1`)。 */
    fun rgbToHsv(r: Int, g: Int, b: Int): HsvColor {
        val rf = r.coerceIn(0, 255) / 255f
        val gf = g.coerceIn(0, 255) / 255f
        val bf = b.coerceIn(0, 255) / 255f
        val max = maxOf(rf, gf, bf)
        val min = minOf(rf, gf, bf)
        val delta = max - min

        val h = when {
            delta <= 1e-6f -> 0f
            max == rf -> 60f * (((gf - bf) / delta) % 6f)
            max == gf -> 60f * (((bf - rf) / delta) + 2f)
            else -> 60f * (((rf - gf) / delta) + 4f)
        }.let { if (it < 0f) it + 360f else it }

        val s = if (max <= 1e-6f) 0f else delta / max
        return HsvColor(h = h, s = s, v = max)
    }

    /** 在 [frame] 的指定 ROI 内按 HSV 范围查找所有命中色点（零整图拷贝）。 */
    fun findAllHsv(
        frame: FrameBuffer,
        range: HsvRange,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = Int.MAX_VALUE,
        roiH: Int = Int.MAX_VALUE,
        step: Int = 1,
        limit: Int = 100,
    ): List<PixelPoint> {
        if (!frame.isValid || roiW <= 0 || roiH <= 0) return emptyList()
        val safeRange = range.sanitized()
        val safeStep = step.coerceAtLeast(1)
        val safeLimit = limit.coerceIn(1, SingleFrameCache.MAX_FIND_COLORS_LIMIT)
        val x0 = roiX.coerceIn(0, frame.width)
        val y0 = roiY.coerceIn(0, frame.height)
        val x1 = (roiX.toLong() + roiW.toLong()).coerceIn(0L, frame.width.toLong()).toInt()
        val y1 = (roiY.toLong() + roiH.toLong()).coerceIn(0L, frame.height.toLong()).toInt()
        if (x0 >= x1 || y0 >= y1) return emptyList()

        val buf = frame.buffer
        val hits = ArrayList<PixelPoint>(minOf(16, safeLimit))
        var y = y0
        while (y < y1) {
            val rowBase = y * frame.stride
            var x = x0
            while (x < x1) {
                val off = rowBase + x * 4
                val r = buf.get(off).toInt() and 0xFF
                val g = buf.get(off + 1).toInt() and 0xFF
                val b = buf.get(off + 2).toInt() and 0xFF
                if (matchesHsvInline(r, g, b, safeRange)) {
                    hits.add(PixelPoint(x, y))
                    if (hits.size >= safeLimit) return hits
                }
                x += safeStep
            }
            y += safeStep
        }
        return hits
    }

    /** 统计 ROI 内匹配目标 RGB（容差 [tolerance]）的像素占比。 */
    fun computeColorRatio(
        frame: FrameBuffer,
        target: RgbColor,
        tolerance: Int = 16,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = Int.MAX_VALUE,
        roiH: Int = Int.MAX_VALUE,
        step: Int = 1,
    ): ColorRatioResult? {
        if (!frame.isValid || roiW <= 0 || roiH <= 0) return null
        val tol = tolerance.coerceIn(0, 255)
        val safeStep = step.coerceAtLeast(1)
        val x0 = roiX.coerceIn(0, frame.width)
        val y0 = roiY.coerceIn(0, frame.height)
        val x1 = (roiX.toLong() + roiW.toLong()).coerceIn(0L, frame.width.toLong()).toInt()
        val y1 = (roiY.toLong() + roiH.toLong()).coerceIn(0L, frame.height.toLong()).toInt()
        val cw = x1 - x0
        val ch = y1 - y0
        if (cw <= 0 || ch <= 0) return null

        val buf = frame.buffer
        var sampled = 0
        var matched = 0
        var y = y0
        while (y < y1) {
            val rowBase = y * frame.stride
            var x = x0
            while (x < x1) {
                val off = rowBase + x * 4
                val r = buf.get(off).toInt() and 0xFF
                val g = buf.get(off + 1).toInt() and 0xFF
                val b = buf.get(off + 2).toInt() and 0xFF
                if (abs(r - target.r) <= tol && abs(g - target.g) <= tol && abs(b - target.b) <= tol) {
                    matched++
                }
                sampled++
                x += safeStep
            }
            y += safeStep
        }
        if (sampled == 0) return null
        return ColorRatioResult(
            ratio = matched.toDouble() / sampled.toDouble(),
            matchedPixels = matched,
            sampledPixels = sampled,
            roiX = x0,
            roiY = y0,
            roiW = cw,
            roiH = ch,
        )
    }

    /** 统计 ROI 内落入 [range] HSV 区间的像素占比（抗光照/阴影变化）。 */
    fun computeHsvColorRatio(
        frame: FrameBuffer,
        range: HsvRange,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = Int.MAX_VALUE,
        roiH: Int = Int.MAX_VALUE,
        step: Int = 1,
    ): ColorRatioResult? {
        if (!frame.isValid || roiW <= 0 || roiH <= 0) return null
        val safeRange = range.sanitized()
        val safeStep = step.coerceAtLeast(1)
        val x0 = roiX.coerceIn(0, frame.width)
        val y0 = roiY.coerceIn(0, frame.height)
        val x1 = (roiX.toLong() + roiW.toLong()).coerceIn(0L, frame.width.toLong()).toInt()
        val y1 = (roiY.toLong() + roiH.toLong()).coerceIn(0L, frame.height.toLong()).toInt()
        val cw = x1 - x0
        val ch = y1 - y0
        if (cw <= 0 || ch <= 0) return null

        val buf = frame.buffer
        var sampled = 0
        var matched = 0
        var y = y0
        while (y < y1) {
            val rowBase = y * frame.stride
            var x = x0
            while (x < x1) {
                val off = rowBase + x * 4
                val r = buf.get(off).toInt() and 0xFF
                val g = buf.get(off + 1).toInt() and 0xFF
                val b = buf.get(off + 2).toInt() and 0xFF
                if (matchesHsvInline(r, g, b, safeRange)) {
                    matched++
                }
                sampled++
                x += safeStep
            }
            y += safeStep
        }
        if (sampled == 0) return null
        return ColorRatioResult(
            ratio = matched.toDouble() / sampled.toDouble(),
            matchedPixels = matched,
            sampledPixels = sampled,
            roiX = x0,
            roiY = y0,
            roiW = cw,
            roiH = ch,
        )
    }

    private fun matchesHsvInline(r: Int, g: Int, b: Int, range: HsvRange): Boolean {
        val rf = r / 255f
        val gf = g / 255f
        val bf = b / 255f
        val max = maxOf(rf, gf, bf)
        if (max < range.vMin || max > range.vMax) return false
        val min = minOf(rf, gf, bf)
        val delta = max - min
        val s = if (max <= 1e-6f) 0f else delta / max
        if (s < range.sMin || s > range.sMax) return false
        val h = when {
            delta <= 1e-6f -> 0f
            max == rf -> 60f * (((gf - bf) / delta) % 6f)
            max == gf -> 60f * (((bf - rf) / delta) + 2f)
            else -> 60f * (((rf - gf) / delta) + 4f)
        }.let { if (it < 0f) it + 360f else it }
        return if (range.hMin <= range.hMax) {
            h in range.hMin..range.hMax
        } else {
            h >= range.hMin || h <= range.hMax
        }
    }
}
