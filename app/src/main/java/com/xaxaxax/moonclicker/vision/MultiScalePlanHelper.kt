package com.xaxaxax.moonclicker.vision

import com.xaxaxax.moonclicker.script.TemplateRoi
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 多分辨率自适应找图的尺度调度规划器（与 C++ `VisionMatcher::findImageMultiScale` 保持同构算法）。
 *
 * 调度优先级：
 * 1. 上次命中的缓存尺度（[cachedScale]）——命中率最高，稳定场景可 O(1) 首轮命中；
 * 2. 基于模板基准分辨率（[baseWidth]/[baseHeight]）推算的目标缩放锚点及其 ±5% 微调；
 * 3. 显式尺度列表（[explicitScales]）或区间 `[minScale, maxScale]` 内居中由内向外展开的候选序列。
 */
object MultiScalePlanHelper {

    const val MIN_VALID_SCALE = 0.1
    const val MAX_VALID_SCALE = 4.0
    const val MAX_STEPS = 25
    const val DEDUP_EPSILON = 0.005
    const val MIN_TEMPLATE_SIDE_PX = 4

    data class PlanConfig(
        val frameWidth: Int,
        val frameHeight: Int,
        val minScale: Double = 0.5,
        val maxScale: Double = 1.5,
        val steps: Int = 9,
        val explicitScales: List<Double> = emptyList(),
        val baseWidth: Int = 0,
        val baseHeight: Int = 0,
        val cachedScale: Double? = null,
        val useScaleCache: Boolean = true,
    )

    fun buildCandidateScales(config: PlanConfig): List<Double> {
        val candidates = mutableListOf<Double>()

        fun pushScale(raw: Double) {
            if (!raw.isFinite() || raw < MIN_VALID_SCALE || raw > MAX_VALID_SCALE) return
            if (candidates.none { abs(it - raw) < DEDUP_EPSILON }) {
                candidates.add(raw)
            }
        }

        // 1. 缓存尺度优先
        if (config.useScaleCache && config.cachedScale != null) {
            pushScale(config.cachedScale)
        }

        // 2. 基准分辨率锚点及其 ±5% 微调
        if (config.frameWidth > 0 && config.frameHeight > 0 &&
            (config.baseWidth > 0 || config.baseHeight > 0)
        ) {
            val sx = if (config.baseWidth > 0) config.frameWidth.toDouble() / config.baseWidth else 0.0
            val sy = if (config.baseHeight > 0) config.frameHeight.toDouble() / config.baseHeight else 0.0
            if (sx > 0.0 && sy > 0.0) {
                val avg = (sx + sy) * 0.5
                pushScale(avg)
                pushScale(sx)
                pushScale(sy)
                pushScale(avg * 0.95)
                pushScale(avg * 1.05)
            } else {
                val anchor = if (sx > 0.0) sx else sy
                pushScale(anchor)
                pushScale(anchor * 0.95)
                pushScale(anchor * 1.05)
            }
        }

        // 3. 显式尺度列表或居中由内向外扫描
        if (config.explicitScales.isNotEmpty()) {
            config.explicitScales.forEach(::pushScale)
        } else {
            val rawMin = if (config.minScale.isFinite()) config.minScale else 0.5
            val rawMax = if (config.maxScale.isFinite()) config.maxScale else 1.5
            val minS = rawMin.coerceIn(MIN_VALID_SCALE, MAX_VALID_SCALE)
            val maxS = rawMax.coerceIn(minS, MAX_VALID_SCALE)
            val count = config.steps.coerceIn(1, MAX_STEPS)
            val sweep = if (count == 1 || abs(maxS - minS) < DEDUP_EPSILON) {
                listOf((minS + maxS) * 0.5)
            } else {
                val step = (maxS - minS) / (count - 1)
                List(count) { i -> minS + step * i }
            }
            val pivot = if (1.0 in minS..maxS) 1.0 else (minS + maxS) * 0.5
            sweep.sortedBy { abs(it - pivot) }.forEach(::pushScale)
        }

        return candidates
    }

    /**
     * 判断在 [scale] 下缩放后的模板尺寸是否满足最小边长且不越出目标区域。
     */
    fun scaledTemplateSizeOrNull(
        templateWidth: Int,
        templateHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
        scale: Double,
    ): Pair<Int, Int>? {
        if (templateWidth <= 0 || templateHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) return null
        if (!scale.isFinite() || scale <= 0.0) return null
        val rawW = templateWidth.toDouble() * scale
        val rawH = templateHeight.toDouble() * scale
        if (!rawW.isFinite() || !rawH.isFinite() || rawW > targetWidth.toDouble() + 0.5 || rawH > targetHeight.toDouble() + 0.5) {
            return null
        }
        val w = rawW.roundToInt()
        val h = rawH.roundToInt()
        if (w < MIN_TEMPLATE_SIDE_PX || h < MIN_TEMPLATE_SIDE_PX) return null
        if (w > targetWidth || h > targetHeight) return null
        return w to h
    }

    data class RotationAwarePlan(
        val targetWidth: Int,
        val targetHeight: Int,
        val deltaQuarterTurns: Int,
        val orientationFlipped: Boolean,
        val rawRoiValidation: RoiValidationResult?,
        val projectedRoi: TemplateRoi?,
        val candidateScales: List<Double>,
        val scaledTemplateSizes: List<Pair<Double, Pair<Int, Int>>>,
    )

    /**
     * 结合基准分辨率/旋转角与目标显示几何，生成旋转感知的多尺度候选列表与投影 ROI，
     * 用于端到端校验 `VirtualDisplays` 旋转或多分辨率切换后模板匹配与坐标偏移一致性。
     */
    fun buildRotationAwarePlan(
        baseWidth: Int,
        baseHeight: Int,
        baseRotation: Int,
        target: DisplayGeometrySnapshot,
        templateRoi: TemplateRoi? = null,
        templateWidth: Int = 0,
        templateHeight: Int = 0,
    ): RotationAwarePlan {
        val normBase = DisplayCoordinateGeometry.normalizeQuarterTurns(baseRotation)
        val delta = DisplayCoordinateGeometry.normalizeQuarterTurns(target.normalizedRotation - normBase)
        val flipped = (delta == 1 || delta == 3)
        val alignedBaseW = if (flipped) baseHeight else baseWidth
        val alignedBaseH = if (flipped) baseWidth else baseHeight

        val rawValidation = templateRoi?.let {
            DisplayCoordinateGeometry.validateRoiForDisplay(it, target.logicalWidth, target.logicalHeight)
        }
        val projected = if (templateRoi != null && baseWidth > 0 && baseHeight > 0) {
            val rotated = if (delta == 0) {
                templateRoi
            } else {
                DisplayCoordinateGeometry.rotateRoi(templateRoi, baseWidth, baseHeight, delta)
            }
            DisplayCoordinateGeometry.scaleRoi(
                roi = rotated,
                fromWidth = alignedBaseW,
                fromHeight = alignedBaseH,
                toWidth = target.logicalWidth,
                toHeight = target.logicalHeight,
            )
        } else {
            templateRoi?.let {
                DisplayCoordinateGeometry.clampRoi(it, target.logicalWidth, target.logicalHeight)
            }
        }

        val scales = buildCandidateScales(
            PlanConfig(
                frameWidth = target.logicalWidth,
                frameHeight = target.logicalHeight,
                baseWidth = alignedBaseW,
                baseHeight = alignedBaseH,
            )
        )
        val roiW = projected?.w ?: target.logicalWidth
        val roiH = projected?.h ?: target.logicalHeight
        val validScaledSizes = if (templateWidth > 0 && templateHeight > 0) {
            scales.mapNotNull { s ->
                scaledTemplateSizeOrNull(templateWidth, templateHeight, roiW, roiH, s)?.let { s to it }
            }
        } else {
            emptyList()
        }

        return RotationAwarePlan(
            targetWidth = target.logicalWidth,
            targetHeight = target.logicalHeight,
            deltaQuarterTurns = delta,
            orientationFlipped = flipped,
            rawRoiValidation = rawValidation,
            projectedRoi = projected,
            candidateScales = scales,
            scaledTemplateSizes = validScaledSizes,
        )
    }
}
