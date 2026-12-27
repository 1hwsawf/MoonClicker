package com.xaxaxax.moonclicker.vision

import com.xaxaxax.moonclicker.script.TemplateRoi
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 虚拟屏与实体屏的逻辑几何快照（与 ADR-0017 / DisplayControl 保持一致）。
 *
 * - [surfaceWidth] / [surfaceHeight] 为显示建立时的自然尺寸（不随旋转变化）。
 * - [rotation] 为 `Surface.ROTATION_*`（0..3，对应 0°/90°/180°/270°）。
 * - [logicalWidth] / [logicalHeight] 为转正后的当前逻辑尺寸，`vision.*` 与 `input.*` 均以此坐标系为准。
 */
data class DisplayGeometrySnapshot(
    val surfaceWidth: Int,
    val surfaceHeight: Int,
    val rotation: Int = 0,
    val densityDpi: Int = 320,
) {
    val normalizedRotation: Int get() = ((rotation % 4) + 4) % 4
    val isQuarterTurned: Boolean get() = normalizedRotation == 1 || normalizedRotation == 3
    val logicalWidth: Int get() = if (isQuarterTurned) surfaceHeight else surfaceWidth
    val logicalHeight: Int get() = if (isQuarterTurned) surfaceWidth else surfaceHeight
    val isLandscape: Boolean get() = logicalWidth > logicalHeight
}

data class LogicalPoint(val x: Int, val y: Int)

data class RoiValidationResult(
    val valid: Boolean,
    val outOfBounds: Boolean,
    val orientationMismatchLikely: Boolean,
    val clippedRoi: TemplateRoi?,
    val reason: String,
)

data class VisionToInputAlignment(
    val inputX: Int,
    val inputY: Int,
    val inBounds: Boolean,
    val clamped: Boolean,
    val driftPx: Double,
)

/**
 * 多分辨率与旋转场景下的 `vision.*` ↔ `input.*` 逻辑坐标一致性校验与映射核心。
 *
 * 纯 Kotlin 实现（零 Android Framework 依赖），同时服务于：
 * - 模板 ROI 跨分辨率/旋转投影与越界检测；
 * - 缩放截图坐标与逻辑显示坐标的双向换算；
 * - 视觉匹配命中框到输入注入坐标的漂移/越界校验；
 * - Workbench MCP `verify_display_coordinates` 诊断工具。
 */
object DisplayCoordinateGeometry {

    fun normalizeQuarterTurns(turns: Int): Int = ((turns % 4) + 4) % 4

    /**
     * 将旧逻辑坐标系 ([width] x [height]) 下的点按顺时针旋转 [deltaQuarterTurns] 个 90° 后，
     * 映射到新逻辑坐标系。满足 `rotatePoint` 与 `inverseRotatePoint` 严格可逆。
     */
    fun rotatePoint(
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        deltaQuarterTurns: Int,
    ): LogicalPoint {
        require(width > 0 && height > 0) { "width and height must be positive" }
        return when (normalizeQuarterTurns(deltaQuarterTurns)) {
            0 -> LogicalPoint(x, y)
            1 -> LogicalPoint(height - 1 - y, x)
            2 -> LogicalPoint(width - 1 - x, height - 1 - y)
            else -> LogicalPoint(y, width - 1 - x)
        }
    }

    /** [rotatePoint] 的精确逆变换（给定旋转前的原始 [origWidth] x [origHeight]）。 */
    fun inverseRotatePoint(
        x: Int,
        y: Int,
        origWidth: Int,
        origHeight: Int,
        deltaQuarterTurns: Int,
    ): LogicalPoint {
        val turns = normalizeQuarterTurns(deltaQuarterTurns)
        val rotatedW = if (turns == 1 || turns == 3) origHeight else origWidth
        val rotatedH = if (turns == 1 || turns == 3) origWidth else origHeight
        return rotatePoint(x, y, rotatedW, rotatedH, 4 - turns)
    }

    /**
     * 将旧逻辑坐标系 ([width] x [height]) 下的 [TemplateRoi] 按顺时针旋转 [deltaQuarterTurns] 个 90°。
     * 四次连续 90° 旋转或正反旋转后精确还原为原 [TemplateRoi]。
     */
    fun rotateRoi(
        roi: TemplateRoi,
        width: Int,
        height: Int,
        deltaQuarterTurns: Int,
    ): TemplateRoi {
        require(width > 0 && height > 0) { "width and height must be positive" }
        require(roi.w > 0 && roi.h > 0) { "roi dimensions must be positive" }
        return when (normalizeQuarterTurns(deltaQuarterTurns)) {
            0 -> roi
            1 -> TemplateRoi(
                x = height - (roi.y + roi.h),
                y = roi.x,
                w = roi.h,
                h = roi.w,
            )
            2 -> TemplateRoi(
                x = width - (roi.x + roi.w),
                y = height - (roi.y + roi.h),
                w = roi.w,
                h = roi.h,
            )
            else -> TemplateRoi(
                x = roi.y,
                y = width - (roi.x + roi.w),
                w = roi.h,
                h = roi.w,
            )
        }
    }

    /**
     * 按源分辨率 ([fromWidth] x [fromHeight]) → 目标分辨率 ([toWidth] x [toHeight]) 等比投影 ROI，
     * 并裁剪到目标画布边界内。
     */
    fun scaleRoi(
        roi: TemplateRoi,
        fromWidth: Int,
        fromHeight: Int,
        toWidth: Int,
        toHeight: Int,
    ): TemplateRoi? {
        if (fromWidth <= 0 || fromHeight <= 0 || toWidth <= 0 || toHeight <= 0) return null
        if (roi.w <= 0 || roi.h <= 0) return null
        val sx = toWidth.toDouble() / fromWidth
        val sy = toHeight.toDouble() / fromHeight
        val x = (roi.x * sx).roundToInt()
        val y = (roi.y * sy).roundToInt()
        val w = (roi.w * sx).roundToInt().coerceAtLeast(1)
        val h = (roi.h * sy).roundToInt().coerceAtLeast(1)
        return clampRoi(TemplateRoi(x, y, w, h), toWidth, toHeight)
    }

    /** 将 ROI 裁剪到 `[0, frameWidth) x [0, frameHeight)` 有效区域（使用 Long 防整数溢出）；完全无交集时返回 null。 */
    fun clampRoi(roi: TemplateRoi, frameWidth: Int, frameHeight: Int): TemplateRoi? {
        if (frameWidth <= 0 || frameHeight <= 0 || roi.w <= 0 || roi.h <= 0) return null
        val fw = frameWidth.toLong()
        val fh = frameHeight.toLong()
        val left = roi.x.toLong().coerceIn(0L, fw)
        val top = roi.y.toLong().coerceIn(0L, fh)
        val right = (roi.x.toLong() + roi.w.toLong()).coerceIn(0L, fw)
        val bottom = (roi.y.toLong() + roi.h.toLong()).coerceIn(0L, fh)
        val w = right - left
        val h = bottom - top
        if (w <= 0L || h <= 0L) return null
        return TemplateRoi(left.toInt(), top.toInt(), w.toInt(), h.toInt())
    }

    /**
     * 校验给定 [roi] 在目标逻辑屏幕 ([displayWidth] x [displayHeight]) 上是否有效，
     * 并主动识别“竖屏 ROI 误用于横屏（或反之）”的旋转错配风险。
     */
    fun validateRoiForDisplay(
        roi: TemplateRoi,
        displayWidth: Int,
        displayHeight: Int,
    ): RoiValidationResult {
        if (displayWidth <= 0 || displayHeight <= 0) {
            return RoiValidationResult(
                valid = false,
                outOfBounds = true,
                orientationMismatchLikely = false,
                clippedRoi = null,
                reason = "Invalid display dimensions: ${displayWidth}x$displayHeight",
            )
        }
        if (roi.w <= 0 || roi.h <= 0) {
            return RoiValidationResult(
                valid = false,
                outOfBounds = true,
                orientationMismatchLikely = false,
                clippedRoi = null,
                reason = "ROI width and height must be positive (got ${roi.w}x${roi.h})",
            )
        }
        val rightLong = roi.x.toLong() + roi.w.toLong()
        val bottomLong = roi.y.toLong() + roi.h.toLong()
        val inBounds = roi.x >= 0 && roi.y >= 0 &&
            rightLong <= displayWidth.toLong() && bottomLong <= displayHeight.toLong()
        val clipped = clampRoi(roi, displayWidth, displayHeight)
        if (inBounds) {
            return RoiValidationResult(
                valid = true,
                outOfBounds = false,
                orientationMismatchLikely = false,
                clippedRoi = roi,
                reason = "OK",
            )
        }
        val fitsSwapped = roi.x >= 0 && roi.y >= 0 &&
            rightLong <= displayHeight.toLong() && bottomLong <= displayWidth.toLong()
        val reason = when {
            clipped == null && fitsSwapped ->
                "ROI (${roi.x},${roi.y},${roi.w}x${roi.h}) is completely outside ${displayWidth}x$displayHeight but fits swapped ${displayHeight}x$displayWidth (likely rotation mismatch)"
            clipped == null ->
                "ROI (${roi.x},${roi.y},${roi.w}x${roi.h}) is completely outside ${displayWidth}x$displayHeight"
            fitsSwapped ->
                "ROI (${roi.x},${roi.y},${roi.w}x${roi.h}) partially exceeds ${displayWidth}x$displayHeight and fits swapped orientation (possible rotation mismatch)"
            else ->
                "ROI (${roi.x},${roi.y},${roi.w}x${roi.h}) exceeds ${displayWidth}x$displayHeight"
        }
        return RoiValidationResult(
            valid = false,
            outOfBounds = true,
            orientationMismatchLikely = fitsSwapped,
            clippedRoi = clipped,
            reason = reason,
        )
    }

    /**
     * 将经过 `DisplayScreenshot` 等比缩放后的截图坐标反算回逻辑显示坐标，并限制在显示范围内。
     */
    fun mapScreenshotPointToLogical(
        screenshotX: Double,
        screenshotY: Double,
        screenshotWidth: Int,
        screenshotHeight: Int,
        logicalWidth: Int,
        logicalHeight: Int,
    ): LogicalPoint {
        require(screenshotX.isFinite() && screenshotY.isFinite()) { "screenshot coordinates must be finite" }
        require(screenshotWidth > 0 && screenshotHeight > 0) { "screenshot dimensions must be positive" }
        require(logicalWidth > 0 && logicalHeight > 0) { "logical dimensions must be positive" }
        val lx = (screenshotX * logicalWidth.toDouble() / screenshotWidth.toDouble())
            .roundToInt()
            .coerceIn(0, logicalWidth - 1)
        val ly = (screenshotY * logicalHeight.toDouble() / screenshotHeight.toDouble())
            .roundToInt()
            .coerceIn(0, logicalHeight - 1)
        return LogicalPoint(lx, ly)
    }

    /**
     * 将 `vision.*` 匹配命中的矩形框中心（加可选偏移 [offsetX]/[offsetY]）映射为 `input.*` 逻辑点击坐标，
     * 并报告是否越界/被裁剪以及漂移像素距离。
     */
    fun mapVisionMatchToInputPoint(
        matchX: Int,
        matchY: Int,
        matchW: Int,
        matchH: Int,
        logicalWidth: Int,
        logicalHeight: Int,
        offsetX: Int = 0,
        offsetY: Int = 0,
    ): VisionToInputAlignment {
        require(logicalWidth > 0 && logicalHeight > 0) { "logical dimensions must be positive" }
        val rawX = matchX.toDouble() + matchW / 2.0 + offsetX.toDouble()
        val rawY = matchY.toDouble() + matchH / 2.0 + offsetY.toDouble()
        val roundedX = rawX.roundToInt()
        val roundedY = rawY.roundToInt()
        val inBounds = roundedX in 0 until logicalWidth && roundedY in 0 until logicalHeight
        val clampedX = roundedX.coerceIn(0, logicalWidth - 1)
        val clampedY = roundedY.coerceIn(0, logicalHeight - 1)
        val dx = clampedX - rawX
        val dy = clampedY - rawY
        val drift = kotlin.math.hypot(dx, dy)
        return VisionToInputAlignment(
            inputX = clampedX,
            inputY = clampedY,
            inBounds = inBounds,
            clamped = clampedX != roundedX || clampedY != roundedY,
            driftPx = abs(drift),
        )
    }
}
