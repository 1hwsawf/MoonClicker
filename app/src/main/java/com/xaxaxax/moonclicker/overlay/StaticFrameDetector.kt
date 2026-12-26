package com.xaxaxax.moonclicker.overlay

import android.graphics.Bitmap
import kotlin.math.abs

/**
 * 画面静止检测工具：对两帧缩略图进行均匀网格采样并计算平均亮度变化百分比（0.0 ~ 100.0）。
 * 当变化百分比 <= 用户设定的阈值（如 3%）时，判定画面处于静止状态。
 */
object StaticFrameDetector {

    /**
     * 计算两张 Bitmap 的平均灰度差异百分比（0.0f ~ 100.0f）。
     * 若任一 Bitmap 已回收或尺寸不一致，直接返回 100f（视为画面已变化）。
     */
    fun diffPercent(prev: Bitmap, curr: Bitmap, gridSize: Int = 24): Float {
        if (prev.isRecycled || curr.isRecycled) return 100f
        if (prev.width != curr.width || prev.height != curr.height) return 100f
        if (prev.width <= 0 || prev.height <= 0) return 100f
        val cols = gridSize.coerceAtLeast(4).coerceAtMost(prev.width)
        val rows = gridSize.coerceAtLeast(4).coerceAtMost(prev.height)

        var totalDiff = 0L
        var samples = 0
        for (r in 0 until rows) {
            val y = ((r + 0.5f) * prev.height / rows).toInt().coerceIn(0, prev.height - 1)
            for (c in 0 until cols) {
                val x = ((c + 0.5f) * prev.width / cols).toInt().coerceIn(0, prev.width - 1)
                val p1 = prev.getPixel(x, y)
                val p2 = curr.getPixel(x, y)
                val l1 = luma(p1)
                val l2 = luma(p2)
                totalDiff += abs(l1 - l2)
                samples++
            }
        }
        if (samples == 0) return 100f
        return ((totalDiff.toDouble() / (samples.toDouble() * 255.0)) * 100.0)
            .toFloat()
            .coerceIn(0f, 100f)
    }

    /** 纯像素数组版本，便于 JVM 单元测试直接验证阈值算法。 */
    fun diffPercent(prevPixels: IntArray, currPixels: IntArray): Float {
        if (prevPixels.size != currPixels.size || prevPixels.isEmpty()) return 100f
        var totalDiff = 0L
        for (i in prevPixels.indices) {
            totalDiff += abs(luma(prevPixels[i]) - luma(currPixels[i]))
        }
        return ((totalDiff.toDouble() / (prevPixels.size.toDouble() * 255.0)) * 100.0)
            .toFloat()
            .coerceIn(0f, 100f)
    }

    private fun luma(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (r * 77 + g * 150 + b * 29) ushr 8
    }
}
