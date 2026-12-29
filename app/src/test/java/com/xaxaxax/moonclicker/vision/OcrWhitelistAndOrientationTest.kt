package com.xaxaxax.moonclicker.vision

import com.xaxaxax.moonclicker.ocr.OcrPreset
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M6-1 OCR 字符白名单、置信度阈值过滤与 ROI 方向矫正端到端契约测试。
 */
class OcrWhitelistAndOrientationTest {

    @Test
    fun whitelistPresetsAndConfidenceThresholdFilterLinesAccurately() {
        val raw = listOf(
            OcrTextLine("HP: 1,250 / 3,000", confidence = 0.95f, x = 10, y = 10, w = 80, h = 20),
            OcrTextLine("Lv.99", confidence = 0.60f, x = 10, y = 40, w = 40, h = 20),
            OcrTextLine("无数字文本", confidence = 0.99f, x = 10, y = 70, w = 50, h = 20),
            OcrTextLine("999", confidence = Float.NaN, x = 10, y = 90, w = 30, h = 20),
        )

        // 纯数字 + 最低置信度 0.80 -> 仅保留首行数字，丢弃低置信度、纯中文与 NaN 置信度行
        val digitsOnly = OcrPostProcessor.filterLines(
            raw,
            OcrRecognizeOptions(digitsOnly = true, minConfidence = 0.80f),
        )
        assertEquals(1, digitsOnly.size)
        assertEquals("12503000", digitsOnly[0].text)

        // 数值别名 "number" 保留逗号与斜杠
        val numberPreset = OcrPostProcessor.filterLines(
            raw,
            OcrRecognizeOptions(whitelist = "number", minConfidence = 0.80f),
        )
        assertEquals(1, numberPreset.size)
        assertEquals("1,250/3,000", numberPreset[0].text)

        // 自定义中文+数字白名单 + 非有限置信度阈值兜底为 0
        val custom = OcrPostProcessor.filterLines(
            raw,
            OcrRecognizeOptions(whitelist = "无数字9", minConfidence = Float.NaN),
        )
        assertEquals(2, custom.size)
        assertEquals("99", custom[0].text)
        assertEquals("无数字", custom[1].text)
    }

    @Test
    fun cropAndPreprocessRotatesRoiPixelsCorrectlyFor90_180_270() {
        // 构造 4x2 图像，每个像素的 R 通道唯一编码 (y * 10 + x)
        val w = 4
        val h = 2
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val off = (y * w + x) * 4
                rgba[off] = (y * 10 + x).toByte()
                rgba[off + 3] = 255.toByte()
            }
        }
        val frame = FrameBuffer(
            width = w,
            height = h,
            stride = w * 4,
            frameId = 1L,
            timestampMs = 100L,
            buffer = ByteBuffer.wrap(rgba),
            locked = false,
            reused = false,
        )

        // 90° 顺时针：4x2 -> 2x4，新左上角 (0, 0) 应来自原左下角 (x=0, y=1) -> 值 10
        val rot90 = OcrImagePreprocessor.cropAndPreprocess(
            frame, 0, 0, 4, 2,
            OcrRecognizeOptions(scale = 1.0f, rotateDegrees = 90),
        )
        assertNotNull(rot90)
        assertEquals(90, rot90!!.appliedRotation)
        // h=2 -> 旋转后高为 4 (<32 会加 pad=8)，验证中心像素 (pad+0, pad+0) 为 10
        val p = rot90.appliedPad
        val w90 = rot90.preprocWidth
        assertEquals(10, rot90.rgbaPixels[((p + 0) * w90 + (p + 0)) * 4].toInt() and 0xFF)
        // 新右上角 (1, 0) 来自原左上角 (0, 0) -> 值 0
        assertEquals(0, rot90.rgbaPixels[((p + 0) * w90 + (p + 1)) * 4].toInt() and 0xFF)

        // 非 90° 倍数角度安全回退为 0°
        val invalid = OcrImagePreprocessor.cropAndPreprocess(
            frame, 0, 0, 4, 2,
            OcrRecognizeOptions(scale = 1.0f, rotateDegrees = 45),
        )
        assertNotNull(invalid)
        assertEquals(0, invalid!!.appliedRotation)
    }

    @Test
    fun restoreRotatedBoxInvertsAllFourOrientations() {
        // 原图 100x40，局部框 (10, 5, 20, 10)
        val unrotW = 100
        val unrotH = 40

        // 0° 恒等
        assertEquals(
            OcrBox(10, 5, 20, 10),
            OcrPostProcessor.restoreRotatedBox(OcrBox(10, 5, 20, 10), unrotW, unrotH, 0),
        )
        // 90° CW: (x=10..30, y=5..15) -> (x'=40-15=25, y'=10, w'=10, h'=20)
        assertEquals(
            OcrBox(10, 5, 20, 10),
            OcrPostProcessor.restoreRotatedBox(OcrBox(25, 10, 10, 20), unrotW, unrotH, 90),
        )
        // 180°: (x'=100-30=70, y'=40-15=25, w'=20, h'=10)
        assertEquals(
            OcrBox(10, 5, 20, 10),
            OcrPostProcessor.restoreRotatedBox(OcrBox(70, 25, 20, 10), unrotW, unrotH, 180),
        )
        // 270° CW: (x'=5, y'=100-30=70, w'=10, h'=20)
        assertEquals(
            OcrBox(10, 5, 20, 10),
            OcrPostProcessor.restoreRotatedBox(OcrBox(5, 70, 10, 20), unrotW, unrotH, 270),
        )
    }

    @Test
    fun endToEndSingleFrameCachePreprocessFilterAndLogPipeline() {
        val w = 40
        val h = 40
        val buf = ByteArray(w * h * 4) { 255.toByte() }
        val cache = SingleFrameCache {
            RawRgbaFrame(width = w, height = h, stride = w * 4, pixels = buf)
        }
        cache.keepFrame(true)
        val frame = cache.getActiveFrame(forceRefresh = false)
        assertNotNull(frame)
        assertTrue(frame!!.reused)

        val opts = OcrRecognizeOptions(
            preset = OcrPreset.FAST,
            scale = 1.0f,
            digitsOnly = true,
            minConfidence = 0.75f,
            rotateDegrees = 270,
        )
        val preproc = OcrImagePreprocessor.cropAndPreprocess(frame, 5, 10, 20, 12, opts)
        assertNotNull(preproc)
        assertEquals(270, preproc!!.appliedRotation)

        val filtered = OcrPostProcessor.filterLines(
            listOf(OcrTextLine("金币: 888", 0.92f, 2, 4, 8, 6)),
            opts,
        )
        assertEquals(1, filtered.size)
        assertEquals("888", filtered[0].text)

        val restored = OcrPostProcessor.restoreRotatedBox(
            OcrBox(filtered[0].x, filtered[0].y, filtered[0].w, filtered[0].h),
            unrotatedW = preproc.cropW,
            unrotatedH = preproc.cropH,
            rotateDegrees = preproc.appliedRotation,
        )
        val absPt = OcrImagePreprocessor.restoreAbsoluteBox(restored.x, restored.y, preproc.cropX, preproc.cropY)
        assertTrue(absPt.x in 5..25 && absPt.y in 10..22)

        val log = OcrImagePreprocessor.formatStructuredLog("onnxruntime", OcrPreset.FAST, preproc, filtered.size, 3.2)
        assertTrue(log.contains("reused=true"))
        assertTrue(log.contains("boxes=1"))
    }
}
