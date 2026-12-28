package com.xaxaxax.moonclicker.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * M1-7 HSV 色彩空间找色与区域颜色占比统计（vision.find_hsv / vision.color_ratio）端到端契约测试。
 */
class HsvColorMatcherTest {

    @Test
    fun rgbToHsv_andHueWrapAroundSanitization() {
        val red = HsvColorMatcher.rgbToHsv(255, 0, 0)
        assertEquals(0f, red.h, 0.01f)
        assertEquals(1f, red.s, 0.01f)
        assertEquals(1f, red.v, 0.01f)

        val green = HsvColorMatcher.rgbToHsv(0, 255, 0)
        assertEquals(120f, green.h, 0.01f)

        val blue = HsvColorMatcher.rgbToHsv(0, 0, 255)
        assertEquals(240f, blue.h, 0.01f)

        // 色相环绕：350°..10° 同时命中 355° 与 5°，拒绝 180°
        val redWrap = HsvRange(hMin = 350f, hMax = 10f, sMin = 0.5f, vMin = 0.3f).sanitized()
        assertTrue(redWrap.matches(355f, 0.8f, 0.7f))
        assertTrue(redWrap.matches(5f, 0.9f, 0.5f))
        assertFalse(redWrap.matches(180f, 0.9f, 0.9f))

        // 非有限浮点参数安全兜底不崩溃
        val dirty = HsvRange(Float.NaN, Float.POSITIVE_INFINITY, Float.NaN, 2f, -1f, Float.NaN).sanitized()
        assertTrue(dirty.hMin.isFinite() && dirty.sMin == 0f && dirty.sMax == 1f && dirty.vMin == 0f && dirty.vMax == 1f)
    }

    @Test
    fun singleFrameCache_hsvFindAndLightingInvariantColorRatioShareLockedFrame() {
        val w = 20
        val h = 10
        val pixels = ByteArray(w * h * 4)
        // 左半区（x in 0..9）：一半亮红 (240, 20, 30)，一半暗阴影红 (120, 10, 15) -> HSV 均属红色
        // 右半区（x in 10..19）：深灰背景 (40, 40, 40)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val off = (y * w + x) * 4
                when {
                    x < 5 -> {
                        pixels[off] = 240.toByte(); pixels[off + 1] = 20; pixels[off + 2] = 30
                    }
                    x < 10 -> {
                        pixels[off] = 120; pixels[off + 1] = 10; pixels[off + 2] = 15
                    }
                    else -> {
                        pixels[off] = 40; pixels[off + 1] = 40; pixels[off + 2] = 40
                    }
                }
                pixels[off + 3] = 255.toByte()
            }
        }

        val grabCount = AtomicInteger(0)
        val cache = SingleFrameCache {
            grabCount.incrementAndGet()
            RawRgbaFrame(width = w, height = h, stride = w * 4, pixels = pixels)
        }
        cache.keepFrame(true)
        assertEquals(1, grabCount.get())

        val redWrap = HsvRange(hMin = 345f, hMax = 15f, sMin = 0.6f, vMin = 0.35f)
        // 1. HSV 颜色占比：亮红 + 暗红均命中 -> 精准占全图 50%
        val hsvRatio = cache.hsvColorRatio(redWrap)
        assertNotNull(hsvRatio)
        assertEquals(0.5, hsvRatio!!.ratio, 1e-6)
        assertEquals(100, hsvRatio.matchedPixels)
        assertEquals(200, hsvRatio.sampledPixels)

        // 2. RGB 颜色占比（小容差仅命中亮红 25%）
        val rgbRatio = cache.colorRatio(RgbColor(240, 20, 30), tolerance = 10)
        assertNotNull(rgbRatio)
        assertEquals(0.25, rgbRatio!!.ratio, 1e-6)

        // 3. findHsv 命中首个红点 (0, 0)，且负 ROI 裁剪不越界
        val firstHit = cache.findHsv(redWrap)
        assertEquals(PixelPoint(0, 0), firstHit)
        val clippedHits = cache.findAllHsv(redWrap, roiX = -5, roiY = 0, roiW = 7, roiH = 1)
        assertEquals(listOf(PixelPoint(0, 0), PixelPoint(1, 0)), clippedHits)

        // 4. 越界 ROI 返回 null
        assertNull(cache.hsvColorRatio(redWrap, roiX = 50, roiY = 50, roiW = 10, roiH = 10))

        // 5. 一帧多用验证：全程仅抓帧 1 次
        assertEquals(1, grabCount.get())
        cache.keepFrame(false)
    }
}
