package com.xaxaxax.moonclicker.vision

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M1-6 透明通道 PNG 掩码找图端到端契约测试。
 */
class AlphaMaskTemplateMatcherTest {

    private fun makeFrame(width: Int, height: Int, bgFn: (Int, Int) -> Triple<Int, Int, Int>): ByteArray {
        val out = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val (r, g, b) = bgFn(x, y)
                val off = (y * width + x) * 4
                out[off] = r.toByte()
                out[off + 1] = g.toByte()
                out[off + 2] = b.toByte()
                out[off + 3] = 255.toByte()
            }
        }
        return out
    }

    private fun makeCrossTemplate(): RgbaTemplate {
        // 5x5 十字图标：中心十字为彩色梯度（alpha=255），四角为透明背景（alpha=0，RGB 刻意设为极端噪声值）
        val w = 5
        val h = 5
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val off = (y * w + x) * 4
                val isCross = (x == 2 || y == 2)
                if (isCross) {
                    rgba[off] = (40 + x * 45).toByte()
                    rgba[off + 1] = (20 + y * 50).toByte()
                    rgba[off + 2] = 200.toByte()
                    rgba[off + 3] = 255.toByte()
                } else {
                    rgba[off] = 255.toByte()
                    rgba[off + 1] = 0.toByte()
                    rgba[off + 2] = 255.toByte()
                    rgba[off + 3] = 0.toByte()
                }
            }
        }
        return RgbaTemplate(w, h, rgba)
    }

    private fun stampTemplate(framePixels: ByteArray, frameW: Int, tpl: RgbaTemplate, dstX: Int, dstY: Int) {
        for (ty in 0 until tpl.height) {
            for (tx in 0 until tpl.width) {
                val sOff = (ty * tpl.width + tx) * 4
                val a = tpl.rgbaPixels[sOff + 3].toInt() and 0xFF
                if (a >= 128) {
                    val dOff = ((dstY + ty) * frameW + (dstX + tx)) * 4
                    framePixels[dOff] = tpl.rgbaPixels[sOff]
                    framePixels[dOff + 1] = tpl.rgbaPixels[sOff + 1]
                    framePixels[dOff + 2] = tpl.rgbaPixels[sOff + 2]
                    framePixels[dOff + 3] = 255.toByte()
                }
            }
        }
    }

    @Test
    fun alphaMaskIgnoresTransparentCornersAcrossDifferentBackgrounds() {
        val tpl = makeCrossTemplate()
        assertTrue(tpl.hasTransparentMask())
        assertEquals(9, tpl.opaquePixelCount())

        // 背景刻意使用高频彩色棋盘噪声，彻底不同于模板透明角的颜色
        val w = 32
        val h = 24
        val pixels = makeFrame(w, h) { x, y ->
            if ((x + y) % 2 == 0) Triple(15, 180, 30) else Triple(220, 210, 10)
        }
        stampTemplate(pixels, w, tpl, dstX = 14, dstY = 9)

        val frame = FrameBuffer(w, h, w * 4, 1L, 100L, ByteBuffer.wrap(pixels), locked = false, reused = false)
        val hit = AlphaMaskTemplateMatcher.matchBest(frame, tpl, threshold = 0.95)
        assertNotNull(hit)
        assertEquals(14, hit!!.x)
        assertEquals(9, hit.y)
        assertTrue(hit.usedAlphaMask)
        assertTrue("Expected near-perfect masked NCC, got ${hit.confidence}", hit.confidence >= 0.99)
    }

    @Test
    fun fullyTransparentTemplateReturnsNullAndFlatForegroundUsesFallback() {
        val w = 20
        val h = 20
        val pixels = makeFrame(w, h) { _, _ -> Triple(30, 30, 30) }
        val frame = FrameBuffer(w, h, w * 4, 1L, 100L, ByteBuffer.wrap(pixels), locked = false, reused = false)

        // 全透明模板 -> 返回 null，不产生 NaN
        val emptyTpl = RgbaTemplate(4, 4, ByteArray(4 * 4 * 4))
        assertFalse(emptyTpl.hasTransparentMask())
        assertNull(AlphaMaskTemplateMatcher.matchBest(frame, emptyTpl, threshold = 0.5))

        // 纯色（零方差）前景 + 透明背景 -> 经归一化相似度回退准确命中
        val flatPixels = ByteArray(4 * 4 * 4)
        for (y in 1..2) {
            for (x in 1..2) {
                val off = (y * 4 + x) * 4
                flatPixels[off] = 240.toByte()
                flatPixels[off + 1] = 200.toByte()
                flatPixels[off + 2] = 50.toByte()
                flatPixels[off + 3] = 255.toByte()
            }
        }
        val flatTpl = RgbaTemplate(4, 4, flatPixels)
        stampTemplate(pixels, w, flatTpl, dstX = 8, dstY = 6)

        val hit = AlphaMaskTemplateMatcher.matchBest(frame, flatTpl, threshold = 0.98)
        assertNotNull(hit)
        assertEquals(8, hit!!.x)
        assertEquals(6, hit.y)
        assertTrue(hit.confidence >= 0.99)
    }

    @Test
    fun multiHitNmsNegativeRoiAndSingleFrameCacheReuseWorkEndToEnd() {
        val tpl = makeCrossTemplate()
        val w = 40
        val h = 30
        val pixels = makeFrame(w, h) { x, y -> if ((x + y) % 2 == 0) Triple(20, 190, 30) else Triple(210, 40, 220) }
        stampTemplate(pixels, w, tpl, dstX = 4, dstY = 5)
        stampTemplate(pixels, w, tpl, dstX = 26, dstY = 18)

        var grabs = 0
        val cache = SingleFrameCache {
            grabs++
            RawRgbaFrame(w, h, w * 4, pixels = pixels)
        }
        cache.keepFrame(true)

        // 连续两次调用共用锁定缓存，抓帧次数保持为 1
        val allHits = cache.findAllTemplatesMasked(tpl, threshold = 0.95, roiX = -5, roiY = -5, roiW = 50, roiH = 40)
        assertEquals(2, allHits.size)
        val bestInRightRoi = cache.findTemplateMasked(tpl, threshold = 0.95, roiX = 20, roiY = 10, roiW = 20, roiH = 20)
        assertNotNull(bestInRightRoi)
        assertEquals(26, bestInRightRoi!!.x)
        assertEquals(18, bestInRightRoi.y)
        assertEquals(1, grabs)
    }
}
