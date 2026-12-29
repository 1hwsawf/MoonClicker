package com.xaxaxax.moonclicker.vision

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 内存 RGBA 模板图像（支持 Alpha 透明通道掩码）。
 */
data class RgbaTemplate(
    val width: Int,
    val height: Int,
    val rgbaPixels: ByteArray,
) {
    val isValid: Boolean
        get() {
            if (width <= 0 || height <= 0) return false
            val required = width.toLong() * height.toLong() * 4L
            return required > 0L && required <= AlphaMaskTemplateMatcher.MAX_TEMPLATE_BYTES &&
                rgbaPixels.size.toLong() >= required
        }

    fun opaquePixelCount(alphaThreshold: Int = AlphaMaskTemplateMatcher.DEFAULT_ALPHA_THRESHOLD): Int {
        if (!isValid) return 0
        val thr = alphaThreshold.coerceIn(1, 255)
        var count = 0
        val total = width * height
        for (i in 0 until total) {
            val a = rgbaPixels[i * 4 + 3].toInt() and 0xFF
            if (a >= thr) count++
        }
        return count
    }

    fun hasTransparentMask(alphaThreshold: Int = AlphaMaskTemplateMatcher.DEFAULT_ALPHA_THRESHOLD): Boolean {
        if (!isValid) return false
        val opaque = opaquePixelCount(alphaThreshold)
        return opaque in 1 until (width * height)
    }
}

/**
 * 模板匹配命中结果（逻辑空间坐标）。
 */
data class TemplateMatchHit(
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
    val cx: Double,
    val cy: Double,
    val confidence: Double,
    val usedAlphaMask: Boolean,
)

/**
 * 透明通道 PNG 掩码找图引擎（M1-6）：
 * - 直接从 [FrameBuffer] 按 `y * stride + x * 4` 偏移读取像素，全程零整图拷贝；
 * - 仅对 `alpha >= alphaThreshold` 的不透明像素计算掩码归一化互相关（masked TM_CCOEFF_NORMED），
 *   彻底忽略透明背景对匹配分数的干扰；
 * - 对纯色/零方差前景自动平滑回退至归一化像素相似度，杜绝 `NaN` 漏判；
 * - 支持多目标非极大值抑制（NMS）与负 ROI 边界裁剪。
 */
object AlphaMaskTemplateMatcher {
    const val DEFAULT_ALPHA_THRESHOLD: Int = 128
    const val MAX_TEMPLATE_BYTES: Long = 16L * 1024L * 1024L
    const val MAX_RESULTS: Int = 100

    private data class MaskSample(
        val dx: Int,
        val dy: Int,
        val r: Double,
        val g: Double,
        val b: Double,
    )

    fun matchBest(
        frame: FrameBuffer,
        template: RgbaTemplate,
        threshold: Double = 0.85,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = frame.width,
        roiH: Int = frame.height,
        alphaThreshold: Int = DEFAULT_ALPHA_THRESHOLD,
        step: Int = 1,
    ): TemplateMatchHit? = findAll(
        frame = frame,
        template = template,
        threshold = threshold,
        roiX = roiX,
        roiY = roiY,
        roiW = roiW,
        roiH = roiH,
        alphaThreshold = alphaThreshold,
        step = step,
        limit = 1,
    ).firstOrNull()

    fun findAll(
        frame: FrameBuffer,
        template: RgbaTemplate,
        threshold: Double = 0.85,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = frame.width,
        roiH: Int = frame.height,
        alphaThreshold: Int = DEFAULT_ALPHA_THRESHOLD,
        step: Int = 1,
        limit: Int = 20,
    ): List<TemplateMatchHit> {
        if (!frame.isValid || !template.isValid || roiW <= 0 || roiH <= 0) return emptyList()
        val safeThreshold = if (threshold.isFinite()) threshold.coerceIn(0.0, 1.0) else 0.85
        val safeStep = step.coerceAtLeast(1)
        val safeLimit = limit.coerceIn(1, MAX_RESULTS)
        val alphaThr = alphaThreshold.coerceIn(1, 255)

        val x0 = roiX.coerceIn(0, frame.width)
        val y0 = roiY.coerceIn(0, frame.height)
        val x1 = (roiX.toLong() + roiW.toLong()).coerceIn(0L, frame.width.toLong()).toInt()
        val y1 = (roiY.toLong() + roiH.toLong()).coerceIn(0L, frame.height.toLong()).toInt()
        val maxSearchX = x1 - template.width
        val maxSearchY = y1 - template.height
        if (maxSearchX < x0 || maxSearchY < y0) return emptyList()

        // 预提取所有有效掩码像素（alpha >= alphaThr）
        val samples = ArrayList<MaskSample>(template.width * template.height)
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        for (ty in 0 until template.height) {
            for (tx in 0 until template.width) {
                val off = (ty * template.width + tx) * 4
                val a = template.rgbaPixels[off + 3].toInt() and 0xFF
                if (a >= alphaThr) {
                    val r = (template.rgbaPixels[off].toInt() and 0xFF).toDouble()
                    val g = (template.rgbaPixels[off + 1].toInt() and 0xFF).toDouble()
                    val b = (template.rgbaPixels[off + 2].toInt() and 0xFF).toDouble()
                    samples.add(MaskSample(tx, ty, r, g, b))
                    sumR += r
                    sumG += g
                    sumB += b
                }
            }
        }
        val n = samples.size
        if (n == 0) return emptyList()
        val usedMask = n < template.width * template.height

        val meanTr = sumR / n
        val meanTg = sumG / n
        val meanTb = sumB / n
        val zeroMeanTr = DoubleArray(n)
        val zeroMeanTg = DoubleArray(n)
        val zeroMeanTb = DoubleArray(n)
        var tplEnergy = 0.0
        for (i in 0 until n) {
            val s = samples[i]
            val dr = s.r - meanTr
            val dg = s.g - meanTg
            val db = s.b - meanTb
            zeroMeanTr[i] = dr
            zeroMeanTg[i] = dg
            zeroMeanTb[i] = db
            tplEnergy += dr * dr + dg * dg + db * db
        }
        val isFlatTemplate = tplEnergy < 1e-6
        val buf = frame.buffer
        val stride = frame.stride

        val candidates = ArrayList<TemplateMatchHit>()
        var y = y0
        while (y <= maxSearchY) {
            var x = x0
            while (x <= maxSearchX) {
                val score = if (isFlatTemplate) {
                    computeFlatMaskedScore(buf, stride, x, y, samples)
                } else {
                    computeMaskedNcc(buf, stride, x, y, samples, zeroMeanTr, zeroMeanTg, zeroMeanTb, tplEnergy)
                }
                if (score.isFinite() && score >= safeThreshold) {
                    candidates.add(
                        TemplateMatchHit(
                            x = x,
                            y = y,
                            w = template.width,
                            h = template.height,
                            cx = x + template.width / 2.0,
                            cy = y + template.height / 2.0,
                            confidence = score.coerceIn(0.0, 1.0),
                            usedAlphaMask = usedMask,
                        ),
                    )
                }
                x += safeStep
            }
            y += safeStep
        }

        if (candidates.isEmpty()) return emptyList()
        candidates.sortByDescending { it.confidence }

        // 非极大值抑制：重叠超过模板宽高一半的候选只保留最高分
        val halfW = template.width / 2.0
        val halfH = template.height / 2.0
        val accepted = ArrayList<TemplateMatchHit>(safeLimit)
        for (cand in candidates) {
            val overlaps = accepted.any { prev ->
                abs(prev.x - cand.x) < halfW && abs(prev.y - cand.y) < halfH
            }
            if (!overlaps) {
                accepted.add(cand)
                if (accepted.size >= safeLimit) break
            }
        }
        return accepted
    }

    private fun computeFlatMaskedScore(
        buf: java.nio.ByteBuffer,
        stride: Int,
        x: Int,
        y: Int,
        samples: List<MaskSample>,
    ): Double {
        var totalDiff = 0.0
        val n = samples.size
        for (i in 0 until n) {
            val s = samples[i]
            val off = (y + s.dy) * stride + (x + s.dx) * 4
            val fr = (buf.get(off).toInt() and 0xFF).toDouble()
            val fg = (buf.get(off + 1).toInt() and 0xFF).toDouble()
            val fb = (buf.get(off + 2).toInt() and 0xFF).toDouble()
            totalDiff += abs(fr - s.r) + abs(fg - s.g) + abs(fb - s.b)
        }
        val avgDiff = totalDiff / (n * 3.0)
        return (1.0 - avgDiff / 255.0).coerceIn(0.0, 1.0)
    }

    private fun computeMaskedNcc(
        buf: java.nio.ByteBuffer,
        stride: Int,
        x: Int,
        y: Int,
        samples: List<MaskSample>,
        zeroMeanTr: DoubleArray,
        zeroMeanTg: DoubleArray,
        zeroMeanTb: DoubleArray,
        tplEnergy: Double,
    ): Double {
        val n = samples.size
        var sumFr = 0.0
        var sumFg = 0.0
        var sumFb = 0.0
        for (i in 0 until n) {
            val s = samples[i]
            val off = (y + s.dy) * stride + (x + s.dx) * 4
            sumFr += (buf.get(off).toInt() and 0xFF).toDouble()
            sumFg += (buf.get(off + 1).toInt() and 0xFF).toDouble()
            sumFb += (buf.get(off + 2).toInt() and 0xFF).toDouble()
        }
        val meanFr = sumFr / n
        val meanFg = sumFg / n
        val meanFb = sumFb / n

        var num = 0.0
        var frameEnergy = 0.0
        for (i in 0 until n) {
            val s = samples[i]
            val off = (y + s.dy) * stride + (x + s.dx) * 4
            val dr = (buf.get(off).toInt() and 0xFF).toDouble() - meanFr
            val dg = (buf.get(off + 1).toInt() and 0xFF).toDouble() - meanFg
            val db = (buf.get(off + 2).toInt() and 0xFF).toDouble() - meanFb
            num += dr * zeroMeanTr[i] + dg * zeroMeanTg[i] + db * zeroMeanTb[i]
            frameEnergy += dr * dr + dg * dg + db * db
        }
        if (frameEnergy < 1e-6) return 0.0
        val denom = sqrt(tplEnergy * frameEnergy)
        if (!denom.isFinite() || denom <= 0.0) return 0.0
        return (num / denom).coerceIn(-1.0, 1.0)
    }
}
