package com.xaxaxax.moonclicker.vision

import com.xaxaxax.moonclicker.ocr.OcrPreset
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * `ocr.recognize(x, y, w, h, opts)` 可选预处理参数（向后兼容）。
 */
data class OcrRecognizeOptions(
    val preset: OcrPreset? = null,
    val scale: Float? = null,
    val colors: List<RgbColor> = emptyList(),
    val tolerance: Int = 24,
    val outlineColor: RgbColor? = null,
    val binarize: Boolean = false,
    val whitelist: String? = null,
    val digitsOnly: Boolean = false,
    val minConfidence: Float = 0.0f,
    val rotateDegrees: Int = 0,
)

/**
 * 内存裁剪与预处理结果（全程不落盘、不编解码 PNG）。
 */
data class OcrPreprocessResult(
    val srcWidth: Int,
    val srcHeight: Int,
    val cropX: Int,
    val cropY: Int,
    val cropW: Int,
    val cropH: Int,
    val preprocWidth: Int,
    val preprocHeight: Int,
    val appliedScale: Float,
    val appliedPad: Int,
    val appliedRotation: Int = 0,
    val skipDet: Boolean,
    val frameId: Long,
    val reused: Boolean,
    val rgbaPixels: ByteArray,
)

/**
 * OCR 裁剪、小图单行加速、色彩/描边过滤、二值化与结构化日志输出工具。
 */
object OcrImagePreprocessor {
    const val SINGLE_LINE_HEIGHT_THRESHOLD = 32
    const val DEFAULT_SINGLE_LINE_PAD = 8
    const val DEFAULT_MULTI_LINE_PAD = 0

    /** 预处理输出最大像素数预算（16M 像素 ≈ 64MB RGBA），防止超大 ROI 或高倍率缩放 OOM。 */
    const val MAX_PREPROC_PIXELS: Long = 16_000_000L

    /**
     * 直接从单帧缓存 [frame] 按 (x, y, w, h) clamp 到画面边界并裁剪预处理，全程纯内存操作。
     */
    fun cropAndPreprocess(
        frame: FrameBuffer,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        opts: OcrRecognizeOptions = OcrRecognizeOptions(),
    ): OcrPreprocessResult? {
        if (!frame.isValid || w <= 0 || h <= 0) return null
        val x0 = x.coerceIn(0, frame.width)
        val y0 = y.coerceIn(0, frame.height)
        val x1 = (x.toLong() + w.toLong()).coerceIn(0L, frame.width.toLong()).toInt()
        val y1 = (y.toLong() + h.toLong()).coerceIn(0L, frame.height.toLong()).toInt()
        val cropW = x1 - x0
        val cropH = y1 - y0
        if (cropW <= 0 || cropH <= 0) return null
        val cropPixels = cropW.toLong() * cropH.toLong()
        if (cropPixels <= 0L || cropPixels > MAX_PREPROC_PIXELS) return null

        // 1. 从 FrameBuffer 直接裁剪 ROI 到紧凑 RGBA 数组（不拷贝整图）
        val cropped = ByteArray((cropPixels * 4L).toInt())
        val buf = frame.buffer
        for (row in 0 until cropH) {
            val srcOff = (y0 + row) * frame.stride + x0 * 4
            val dstOff = row * cropW * 4
            for (i in 0 until cropW * 4) {
                cropped[dstOff + i] = buf.get(srcOff + i)
            }
        }

        // 2. 可选颜色过滤（colors + tolerance）+ 描边色 8 邻域校验（outline_color）
        val filtered = if (opts.colors.isNotEmpty()) {
            applyColorAndOutlineFilter(
                rgba = cropped,
                width = cropW,
                height = cropH,
                colors = opts.colors,
                tolerance = opts.tolerance.coerceIn(0, 255),
                outlineColor = opts.outlineColor,
            )
        } else {
            cropped
        }

        // 3. 可选二值化
        if (opts.binarize) {
            applyBinarizeInPlace(filtered)
        }

        // 3.5 可选 ROI 方向矫正（0 / 90 / 180 / 270° 顺时针）
        val appliedRotation = OcrPostProcessor.normalizeRotation(opts.rotateDegrees)
        val (oriented, workW, workH) = when (appliedRotation) {
            90 -> Triple(rotateRgba90Cw(filtered, cropW, cropH), cropH, cropW)
            180 -> Triple(rotateRgba180(filtered, cropW, cropH), cropW, cropH)
            270 -> Triple(rotateRgba270Cw(filtered, cropW, cropH), cropH, cropW)
            else -> Triple(filtered, cropW, cropH)
        }

        // 4. 单行小图（h < 32px）跳过 det，自动 2x~3x 放大并加 padding；按像素预算动态钳制缩放防止 OOM
        val skipDet = workH < SINGLE_LINE_HEIGHT_THRESHOLD
        val desiredScale = when {
            opts.scale != null && opts.scale.isFinite() && opts.scale > 0f -> opts.scale.coerceIn(0.5f, 6.0f)
            skipDet -> if (workH < 18) 3.0f else 2.0f
            else -> 1.0f
        }
        val pad = if (skipDet) DEFAULT_SINGLE_LINE_PAD else DEFAULT_MULTI_LINE_PAD
        val scale = clampScaleToBudget(workW, workH, pad, desiredScale)

        val scaledW = (workW * scale).roundToInt().coerceAtLeast(1)
        val scaledH = (workH * scale).roundToInt().coerceAtLeast(1)
        val outW = scaledW + pad * 2
        val outH = scaledH + pad * 2
        if (outW.toLong() * outH.toLong() > MAX_PREPROC_PIXELS) return null

        val scaled = if (scale == 1.0f) {
            oriented
        } else {
            resizeBilinearRgba(oriented, workW, workH, scaledW, scaledH)
        }

        val padded = if (pad == 0) {
            scaled
        } else {
            padReplicateRgba(scaled, scaledW, scaledH, pad)
        }

        return OcrPreprocessResult(
            srcWidth = frame.width,
            srcHeight = frame.height,
            cropX = x0,
            cropY = y0,
            cropW = cropW,
            cropH = cropH,
            preprocWidth = outW,
            preprocHeight = outH,
            appliedScale = scale,
            appliedPad = pad,
            appliedRotation = appliedRotation,
            skipDet = skipDet,
            frameId = frame.frameId,
            reused = frame.reused,
            rgbaPixels = padded,
        )
    }

    private fun clampScaleToBudget(cropW: Int, cropH: Int, pad: Int, desiredScale: Float): Float {
        val estW = (cropW * desiredScale).roundToInt().coerceAtLeast(1).toLong() + pad * 2L
        val estH = (cropH * desiredScale).roundToInt().coerceAtLeast(1).toLong() + pad * 2L
        if (estW * estH <= MAX_PREPROC_PIXELS) return desiredScale
        val maxScale = sqrt(MAX_PREPROC_PIXELS.toDouble() / (cropW.toDouble() * cropH.toDouble())).toFloat()
        return desiredScale.coerceAtMost(maxScale.coerceAtLeast(0.5f))
    }

    /** 将局部识别框坐标加上裁剪偏移还原为屏幕绝对坐标。 */
    fun restoreAbsoluteBox(localX: Int, localY: Int, cropX: Int, cropY: Int): PixelPoint =
        PixelPoint(localX + cropX, localY + cropY)

    /**
     * 按规范输出单行结构化 OCR 日志：
     * `[OCR] engine=... preset=... src=WxH crop=(x,y,wxh) preproc=WxH scale=... pad=... frame_id=... reused=true/false boxes=... time=...ms`
     */
    fun formatStructuredLog(
        engine: String,
        preset: OcrPreset,
        preproc: OcrPreprocessResult,
        boxes: Int,
        timeMs: Double,
    ): String {
        val cleanEngine = engine.filter { it.code >= 0x20 && it.code != 0x7F && !it.isWhitespace() }
            .ifEmpty { "unknown" }
        val safeTime = if (timeMs.isFinite()) timeMs.coerceAtLeast(0.0) else 0.0
        val safeBoxes = boxes.coerceAtLeast(0)
        val scaleStr = String.format(Locale.US, "%.2f", preproc.appliedScale)
        val timeStr = String.format(Locale.US, "%.1f", safeTime)
        return "[OCR] engine=$cleanEngine preset=${preset.id} " +
            "src=${preproc.srcWidth}x${preproc.srcHeight} " +
            "crop=(${preproc.cropX},${preproc.cropY},${preproc.cropW}x${preproc.cropH}) " +
            "preproc=${preproc.preprocWidth}x${preproc.preprocHeight} " +
            "scale=$scaleStr pad=${preproc.appliedPad} " +
            "frame_id=${preproc.frameId} reused=${preproc.reused} " +
            "boxes=$safeBoxes time=${timeStr}ms"
    }

    private fun colorMatches(r: Int, g: Int, b: Int, target: RgbColor, tol: Int): Boolean =
        abs(r - target.r) <= tol && abs(g - target.g) <= tol && abs(b - target.b) <= tol

    private fun applyColorAndOutlineFilter(
        rgba: ByteArray,
        width: Int,
        height: Int,
        colors: List<RgbColor>,
        tolerance: Int,
        outlineColor: RgbColor?,
    ): ByteArray {
        val out = ByteArray(rgba.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val off = (y * width + x) * 4
                val r = rgba[off].toInt() and 0xFF
                val g = rgba[off + 1].toInt() and 0xFF
                val b = rgba[off + 2].toInt() and 0xFF
                val matchesColor = colors.any { colorMatches(r, g, b, it, tolerance) }
                val keep = if (!matchesColor) {
                    false
                } else if (outlineColor == null) {
                    true
                } else {
                    hasNeighborColor(rgba, width, height, x, y, outlineColor, tolerance)
                }
                if (keep) {
                    out[off] = 0
                    out[off + 1] = 0
                    out[off + 2] = 0
                    out[off + 3] = 255.toByte()
                } else {
                    out[off] = 255.toByte()
                    out[off + 1] = 255.toByte()
                    out[off + 2] = 255.toByte()
                    out[off + 3] = 255.toByte()
                }
            }
        }
        return out
    }

    private fun hasNeighborColor(
        rgba: ByteArray,
        width: Int,
        height: Int,
        cx: Int,
        cy: Int,
        outline: RgbColor,
        tol: Int,
    ): Boolean {
        for (dy in -1..1) {
            val ny = cy + dy
            if (ny !in 0 until height) continue
            for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                val nx = cx + dx
                if (nx !in 0 until width) continue
                val off = (ny * width + nx) * 4
                val r = rgba[off].toInt() and 0xFF
                val g = rgba[off + 1].toInt() and 0xFF
                val b = rgba[off + 2].toInt() and 0xFF
                if (colorMatches(r, g, b, outline, tol)) return true
            }
        }
        return false
    }

    private fun applyBinarizeInPlace(rgba: ByteArray) {
        var i = 0
        while (i + 3 < rgba.size) {
            val r = rgba[i].toInt() and 0xFF
            val g = rgba[i + 1].toInt() and 0xFF
            val b = rgba[i + 2].toInt() and 0xFF
            val lum = (r * 77 + g * 150 + b * 29) ushr 8
            val v: Byte = if (lum >= 128) 255.toByte() else 0
            rgba[i] = v
            rgba[i + 1] = v
            rgba[i + 2] = v
            rgba[i + 3] = 255.toByte()
            i += 4
        }
    }

    private fun resizeBilinearRgba(src: ByteArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): ByteArray {
        val dst = ByteArray(dstW * dstH * 4)
        val xRatio = srcW.toFloat() / dstW.toFloat()
        val yRatio = srcH.toFloat() / dstH.toFloat()
        for (dy in 0 until dstH) {
            val sy = ((dy + 0.5f) * yRatio - 0.5f).coerceIn(0f, (srcH - 1).toFloat())
            val y0 = sy.toInt()
            val y1 = (y0 + 1).coerceAtMost(srcH - 1)
            val wy = sy - y0
            for (dx in 0 until dstW) {
                val sx = ((dx + 0.5f) * xRatio - 0.5f).coerceIn(0f, (srcW - 1).toFloat())
                val x0 = sx.toInt()
                val x1 = (x0 + 1).coerceAtMost(srcW - 1)
                val wx = sx - x0
                val i00 = (y0 * srcW + x0) * 4
                val i10 = (y0 * srcW + x1) * 4
                val i01 = (y1 * srcW + x0) * 4
                val i11 = (y1 * srcW + x1) * 4
                val outOff = (dy * dstW + dx) * 4
                for (c in 0 until 4) {
                    val v00 = src[i00 + c].toInt() and 0xFF
                    val v10 = src[i10 + c].toInt() and 0xFF
                    val v01 = src[i01 + c].toInt() and 0xFF
                    val v11 = src[i11 + c].toInt() and 0xFF
                    val top = v00 + (v10 - v00) * wx
                    val bot = v01 + (v11 - v01) * wx
                    dst[outOff + c] = (top + (bot - top) * wy).roundToInt().coerceIn(0, 255).toByte()
                }
            }
        }
        return dst
    }

    private fun padReplicateRgba(src: ByteArray, srcW: Int, srcH: Int, pad: Int): ByteArray {
        val dstW = srcW + pad * 2
        val dstH = srcH + pad * 2
        val dst = ByteArray(dstW * dstH * 4)
        for (dy in 0 until dstH) {
            val sy = (dy - pad).coerceIn(0, srcH - 1)
            for (dx in 0 until dstW) {
                val sx = (dx - pad).coerceIn(0, srcW - 1)
                val sOff = (sy * srcW + sx) * 4
                val dOff = (dy * dstW + dx) * 4
                dst[dOff] = src[sOff]
                dst[dOff + 1] = src[sOff + 1]
                dst[dOff + 2] = src[sOff + 2]
                dst[dOff + 3] = src[sOff + 3]
            }
        }
        return dst
    }
    private fun rotateRgba90Cw(src: ByteArray, w: Int, h: Int): ByteArray {
        val dst = ByteArray(src.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val sOff = (y * w + x) * 4
                val nx = h - 1 - y
                val ny = x
                val dOff = (ny * h + nx) * 4
                dst[dOff] = src[sOff]
                dst[dOff + 1] = src[sOff + 1]
                dst[dOff + 2] = src[sOff + 2]
                dst[dOff + 3] = src[sOff + 3]
            }
        }
        return dst
    }

    private fun rotateRgba180(src: ByteArray, w: Int, h: Int): ByteArray {
        val dst = ByteArray(src.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val sOff = (y * w + x) * 4
                val nx = w - 1 - x
                val ny = h - 1 - y
                val dOff = (ny * w + nx) * 4
                dst[dOff] = src[sOff]
                dst[dOff + 1] = src[sOff + 1]
                dst[dOff + 2] = src[sOff + 2]
                dst[dOff + 3] = src[sOff + 3]
            }
        }
        return dst
    }

    private fun rotateRgba270Cw(src: ByteArray, w: Int, h: Int): ByteArray {
        val dst = ByteArray(src.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val sOff = (y * w + x) * 4
                val nx = y
                val ny = w - 1 - x
                val dOff = (ny * h + nx) * 4
                dst[dOff] = src[sOff]
                dst[dOff + 1] = src[sOff + 1]
                dst[dOff + 2] = src[sOff + 2]
                dst[dOff + 3] = src[sOff + 3]
            }
        }
        return dst
    }
}
